package io.freemytv;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.util.JsonReader;
import android.util.JsonToken;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Calendar;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Football for the "Futebol" and "Flamengo" tabs: the day's games and the channel that shows each (futnatv.net, which
 * embeds its schedule as JSON in the page), and, from ESPN's public scoreboard (no key, no daily limit), the live
 * score, the minute, the scorers and each team's crest, joined to the games by kickoff time and team names. A game ESPN
 * doesn't list (a lower division, say) keeps its status guessed from the clock, with no score and no crest. Fetched only
 * while the home screen is visible: the scoreboard every minute around games and every 15 minutes otherwise.
 */
final class Football {
    static final int UPCOMING = 0, LIVE = 1, FINISHED = 2, POSTPONED = 3;
    static final String TEAM = "Flamengo";
    static final String FLAMENGO_LOGO = "https://a.espncdn.com/i/teamlogos/soccer/500/819.png";
    private static final TimeZone BRASILIA = TimeZone.getTimeZone("America/Sao_Paulo");
    private static final String SITE = "https://futnatv.net/";
    private static final String LEAGUE_SCORES = "https://site.api.espn.com/apis/site/v2/sports/soccer/";
    private static final String[] EXTRA_LEAGUES = {"esp.copa_del_rey"};
    private static final String SCORES ="https://site.api.espn.com/apis/site/v2/sports/soccer/all/scoreboard?limit=1000&dates=";
    /**
     * futnatv.net's paths around today: the last 7 days (d-7 to d-2, then yesterday), today, tomorrow, then d2 to d7. The
     * past days have each game's result and, for the ones shown on YouTube, the video's address.
     */
    private static final String[] DAYS = {"d-7", "d-6", "d-5", "d-4", "d-3", "d-2", "ontem", "", "amanha", "d2", "d3", "d4", "d5", "d6", "d7"};
    private static final int YESTERDAY = 6, TODAY = 7;
    private static final long TODAY_EVERY = 20 * 60_000L, WEEK_EVERY = 3 * 3_600_000L, PAST_EVERY = 6 * 3_600_000L;
    private static final long LIVE_EVERY = 60_000L, IDLE_EVERY = 15 * 60_000L, GAME_MS = 115 * 60_000L;
    // Replaced when a refresh gets stuck (the stuck thread keeps the old one)
    private static volatile ExecutorService LOADER = Executors.newSingleThreadExecutor();
    /** A refresh still running after this long is stuck: its stack goes to the log and a new one starts. */
    private static final long STUCK_MS = 5 * 60_000L;

    interface Listener { void onFootball(); }

    static final class Game {
        String date = "", time = "", competition = "", round = "", home = "", away = "", broadcast = "", youtubeUrl = "";
        long start;
        int status = UPCOMING;
        int homeGoals = -1, awayGoals = -1;
        String minute = "";     // "67'", "Intervalo", "Pênaltis"; empty when unknown
        boolean scored;         // the score comes from ESPN, not from a guess
        String homeLogo = "", awayLogo = "";    // the crests' addresses (ESPN); empty when unknown
        String homeId = "", awayId = "";        // the clubs' ids (ESPN); empty when unknown
        List<Goal> goals = new ArrayList<>();
        Set<String> homeWords, awayWords;       // the team names as words, for matching (made once)
        Rank homeRank, awayRank;                // the clubs' places on the card (null: none to show)
        Object rankOf;                          // the table those were read from: worked out again when it changes

        boolean flamengo() {
            return home.contains(TEAM) || away.contains(TEAM);
        }

        /** A copy of what the schedule gave (not of the score): rebuild() fills in the copy, so the screen never sees a game half-reset. */
        Game copy() {
            Game g = new Game();
            g.date = date; g.time = time; g.competition = competition; g.round = round; g.home = home; g.away = away;
            g.broadcast = broadcast; g.youtubeUrl = youtubeUrl; g.start = start;
            g.homeWords = homeWords; g.awayWords = awayWords;
            return g;
        }

        int total() {
            return Math.max(0, homeGoals) + Math.max(0, awayGoals);
        }
    }

    /** A club's place in its competition's table, for a game's card; `change` is how many places it went up (down if < 0) since kick-off. */
    static final class Rank {
        int pos, change, color;
        String text = "", move = "";        // "7º" and "▲2", made once
    }

    /** One goal: who scored, when ("23'", "45+2'") and how ("" normal, "pen." penalty, "contra" own goal). */
    static final class Goal {
        boolean home;
        String player = "", minute = "", kind = "";
    }

    /** One broadcaster named in a game's channel text, with the app on the TV that opens it, if we know one. */
    static final class Channel {
        /** Where a click goes first: free-to-air TV, YouTube, the pay channels on Claro TV, then the streaming apps. */
        static final int OPEN_TV = 0, YOUTUBE = 1, CLARO = 2, STREAMING = 3, OTHER = 4;

        final String name;
        final String[] packages;   // the apps that show it (the streaming ones, YouTube; for Claro channels, the fallback)
        final String uri;
        final int kind;
        /** Free-to-air on one region only ("Globo (BA, SP e parte da rede)") and not in the viewer's: not offered. */
        boolean unavailable;
        String note = "";
        /** A Claro channel offered in the Claro tv+ app (beside the same channel on the Claro box, on HDMI). */
        boolean app;
        /** YouTube: the search to open instead of `uri` when that video can't be watched (private, removed). Every channel: the game's clubs. */
        String fallback, home = "", away = "";

        Channel(String name, int kind, String[] packages, String uri) {
            this.name = name;
            this.kind = kind;
            this.packages = packages;
            this.uri = uri;
        }
    }

    /** "globo=4,record=7": the channel numbers on the TV's antenna (config.properties tv_channels), by a word of the name. */
    static String channelNumber(String table, String channel) {
        String n = channel.toLowerCase(Locale.ROOT), best = "";
        int bestLength = 0;
        for (String pair : table.split("[,;]")) {
            int eq = pair.indexOf('=');
            if (eq <= 0) continue;
            String key = pair.substring(0, eq).trim().toLowerCase(Locale.ROOT), number = pair.substring(eq + 1).trim();
            int at = key.isEmpty() ? -1 : n.indexOf(key);
            if (at < 0 || key.length() <= bestLength || !number.matches("[0-9]{1,4}(\\.[0-9]{1,2})?")) continue;
            // "sportv" is not "SporTV 2": a number after the name means another channel, which needs its own entry
            if (n.substring(at + key.length()).matches("^\\s*[0-9].*")) continue;
            best = number;
            bestLength = key.length();
        }
        return best;
    }

    private final Context context;
    private final SharedPreferences store;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final List<Listener> listeners = new ArrayList<>();
    /** Every game futnatv.net lists for the days fetched (yesterday to d7), by start. */
    private volatile List<Game> all = new ArrayList<>();
    private final Map<String, List<Game>> byDate = new HashMap<>();
    /** ESPN's events by the date asked, all sorted by start in `pool`. */
    private final Map<String, List<Ev>> espn = new HashMap<>();
    private volatile Ev[] pool = new Ev[0];
    private volatile long todayAt, weekAt, pastAt, pastScoresAt, scoresAt, scoresFailedAt, siteFailedAt;
    private volatile String scoreNote = "";
    private volatile boolean busy;
    private volatile long busySince;
    private volatile Thread busyThread;
    private volatile int runs;      // which refresh is the current one: a stuck one that ends late doesn't clear `busy`

    private static Football instance;

    /** One for the whole process: the games stay in memory when the home screen is rebuilt. */
    static synchronized Football get(Context c) {
        if (instance == null) instance = new Football(c);
        return instance;
    }

    private Football(Context c) {
        context = c.getApplicationContext();
        store = context.getSharedPreferences("football", Context.MODE_PRIVATE);
        fixtures = savedFixtures();
        czechDir = new java.io.File(context.getFilesDir(), "czech-rounds");
    }

    void addListener(Listener l) { if (!listeners.contains(l)) listeners.add(l); }
    void removeListener(Listener l) { listeners.remove(l); }

    private void notifyListeners() {
        main.post(() -> { for (Listener l : new ArrayList<>(listeners)) l.onFootball(); });
    }

    /** Whether this run has fetched any scores yet: until then a game that began or ended shows "Aguardando placar", not a guess. */
    boolean scoresReady() {
        return pool.length > 0;
    }

    /** Whether the last scoreboard is too old to show a running game's score (the TV was away from the tab, or the fetch is failing). */
    boolean scoresOld() {
        return scoresAt != 0 && System.currentTimeMillis() - scoresAt > 3 * LIVE_EVERY;
    }

    /** Why the scores are missing or old, for the tab to say ("" when all is well). */
    String note() {
        return scoreNote;
    }

    // MARK: - Reading

    /** Everything fetched so far, soonest first. */
    List<Game> games() {
        return all;
    }

    /** The national teams' tournaments: in the picker also between editions (no game in the days fetched), so they can be set in advance. */
    private static final List<String> ALWAYS_LISTED = Arrays.asList("Eurocopa", "Copa América", "Copa Africana de Nações", "Copa do Mundo");

    private static volatile Map<String, String> seen;

    /**
     * Remembers the day each new competition first showed up. One the person already turned on or off isn't new, and nothing
     * is before the first pick: both get "-". (Not "what was there at the first look": the days are still loading then.)
     */
    private static synchronized void stamp(Set<String> names) {
        Map<String, String> m = seen;
        if (m == null) seen = m = Prefs.footballSeen();
        Map<String, Boolean> c = choices;
        if (c == null) choices = c = Prefs.footballChoices();
        boolean changed = false;
        for (String n : names) {
            if (m.containsKey(n) || ALWAYS_LISTED.contains(n)) continue;
            m.put(n, c.isEmpty() || c.containsKey(n) ? "-" : today());
            changed = true;
        }
        if (changed) Prefs.setFootballSeen(new HashMap<>(m));
    }

    /** The day a competition first appeared ("yyyy-MM-dd"), or null when it was there before this was kept. */
    static String firstSeen(String competition) {
        Map<String, String> m = seen;
        if (m == null) seen = m = Prefs.footballSeen();
        String d = m.get(competition);
        return d == null || d.equals("-") ? null : d;
    }

    static boolean excluded(String competition) {
        return EXCLUDED.contains(competition);
    }

    /** The competitions seen on the days fetched, A to Z. */
    List<String> competitions() {
        Set<String> set = new HashSet<>(ALWAYS_LISTED);
        for (Game g : all) set.add(g.competition);
        set.removeAll(EXCLUDED);
        stamp(set);
        List<String> out = new ArrayList<>(set);
        Collections.sort(out, LIST_ORDER);
        return out;
    }

    /** The pickers' groups, in order: Brazil, clubs' continental cups, Europe, the rest of the Americas and the world, national teams, the Czech league last. */
    static int group(String c) {
        if (c.contains("Brasileir") || c.contains("Copa do Brasil") || c.contains("Carioca") || c.contains("Paulista") || c.contains("Paraíba")) return 0;
        if (c.contains("Libertadores") || c.contains("Sul-Americana") || c.contains("Champions League") || c.contains("Europa League")
                || c.contains("Conference League") || c.contains("Mundial de Clubes")) return 1;
        if (c.contains("Tchec")) return 5;      // always last in the list
        if (c.contains("Nations League") || c.contains("Amistoso") || c.contains("Eliminat") || c.contains("Eurocopa") || c.contains("Copa América")
                || c.contains("Copa Africana") || c.contains("Copa do Mundo")) return 4;
        if (c.contains("Ingl") || c.contains("Espanh") || c.contains("Copa do Rei") || c.contains("Itali") || c.contains("Itáli") || c.contains("Alem") || c.contains("Franc")
                || c.contains("Portugu") || c.contains("Neerland") || c.contains("Belg") || c.contains("Turc") || c.contains("Escoc") || c.contains("Suec")
                || c.contains("Dinamarq") || c.contains("Noruegu") || c.contains("Suíç") || c.contains("Greg")) return 2;
        return 3;
    }

    /** Group first, then A to Z inside it (accents ignored); UEFA's three cups together, by rank: Champions, Europa, Conference. */
    static final Comparator<String> LIST_ORDER = new Comparator<String>() {
        @Override public int compare(String a, String b) {
            int o = Integer.compare(group(a), group(b));
            return o != 0 ? o : sortKey(a).compareTo(sortKey(b));
        }
    };

    private static final String[] UEFA_CUPS = {"Champions League", "Europa League", "Conference League"};

    private static String sortKey(String competition) {
        for (int i = 0; i < UEFA_CUPS.length; i++) if (competition.equals(UEFA_CUPS[i])) return plain(UEFA_CUPS[0]) + " " + i;
        return plain(competition);
    }

    private static final java.util.regex.Pattern DEFAULT_LEAGUES = java.util.regex.Pattern.compile(
            "Brasileir.o - S.rie A$|Copa do Brasil|Libertadores|Sul-?Americana|Carioca|Paulista|Liga dos Campe|Liga Europa|Liga Confer|UEFA"
            + "|Europa League|Conference League|Champions League|Campeonato (Ingl|Espanhol|Italiano|Alem|Franc|Portugu|Neerland|Sueco|Dinamarqu)[^(]*$|^MLS$|Brasileir.o - S.rie [BCD]$"
            + "|Copa do Mundo|Copa Africana|Copa das Na..es Africanas|Copa Am.rica|Eurocopa|Copa Africa|Nations League|Amistoso de Sele|Eliminat",
            java.util.regex.Pattern.CASE_INSENSITIVE);

    /**
     * Before the user picks: the Brazilian competitions, the continental cups (Libertadores, Sul-Americana, UEFA Champions,
     * Europa and Conference League), the World Cup and the big European leagues; no women's, youth or lower divisions.
     */
    static boolean defaultLeague(String name) {
        String n = name.toLowerCase(Locale.ROOT);
        return DEFAULT_LEAGUES.matcher(name).find() && !n.contains("femin") && !n.contains("women") && !n.contains("sub-")
                && !n.contains("afc") && !n.contains("(2") && !n.contains("(3");
    }

    /** Country (two letters) or region of each competition, by a word in its futnatv.net name; the first match wins. */
    private static final String[][] FLAGS = {
        {"CONCACAF", "NA"}, {"UEFA", "EU"}, {"Eliminatórias da Eurocopa", "EU"}, {"Copa - Europa", "EU"}, {"América do Sul", "SA"},
        {"Copa - Ásia", "AS"}, {"Eliminat", "WORLD"}, {"Amistoso", "WORLD"}, {"Paraíba", "BR"}, {"do Peru", "PE"},
        {"AFC", "AS"}, {"Brasiliense", "BR"}, {"Santa Catarina", "BR"}, {"Fares Lopes", "BR"}, {"Austral", "AU"}, {"Japon", "JP"},
        {"Sérv", "RS"}, {"Serv", "RS"}, {"Copa Argentina", "AR"}, {"Supercopa Argentina", "AR"}, {"Rússia", "RU"}, {"Russia", "RU"}, {"Portugal", "PT"},
        {"Caribbean", "NA"}, {"Dinamarqu", "DK"}, {"Eurocopa", "EU"}, {"Copa América", "SA"}, {"Copa America", "SA"},
        {"Africana", "WORLD"}, {"Africanas", "WORLD"},
        {"Brasileir", "BR"}, {"Copa do Brasil", "BR"}, {"Carioca", "BR"}, {"Paulista", "BR"}, {"Libertadores", "SA"},
        {"Sul-Americana", "SA"}, {"Sulamericana", "SA"}, {"Champions League", "EU"}, {"Liga Inglesa", "GB"}, {"Ingl", "GB"},
        {"Escoc", "GB"}, {"Espanhol", "ES"}, {"Italiano", "IT"}, {"Alem", "DE"}, {"Franc", "FR"}, {"Portugu", "PT"},
        {"Neerland", "NL"}, {"Belga", "BE"}, {"Turco", "TR"}, {"Grego", "GR"}, {"Russo", "RU"}, {"Suíço", "CH"},
        {"Suico", "CH"}, {"Noruegu", "NO"}, {"Tcheco", "CZ"}, {"Argentino", "AR"}, {"Uruguaio", "UY"}, {"Peruano", "PE"},
        {"Mexicano", "MX"}, {"Liga MX", "MX"}, {"MLS", "US"}, {"NWSL", "US"}, {"Saudita", "SA_AR"}, {"Chin", "CN"},
        {"Central American", "NA"}, {"AFC", "AS"}, {"Copa do Mundo", "WORLD"}, {"Messi", "WORLD"},
        {"Copa do Rei", "ES"}, {"Copa da Alemanha", "DE"}, {"Copa Itália", "IT"}, {"Sueco", "SE"}, {"Egíp", "EG"}, {"Egip", "EG"}, {"Liga Expansion", "MX"},
    };

    /** The flag emoji of the competition's country, a globe for a continent's cup, a ball when unknown. */
    static String flag(String competition) {
        for (String[] f : FLAGS) {
            if (!competition.contains(f[0])) continue;
            switch (f[1]) {
                case "SA": case "NA": return new String(Character.toChars(0x1F30E));       // Americas
                case "AS": return new String(Character.toChars(0x1F30F));                  // Asia
                case "WORLD": return new String(Character.toChars(0x1F30D));               // world
                case "EU": return regional("EU");
                case "SA_AR": return regional("SA");
                default: return regional(f[1]);
            }
        }
        return "⚽";
    }

    /**
     * ESPN's league logo ids for the international competitions (clubs of many countries): the continental cups and the
     * World Cup. The national and state ones show their country's flag instead (flagImage). The first match wins.
     */
    private static final Object[][] LOGOS = {
        {"Women's Champions", 2408}, {"Champions League 2", 2243}, {"AFC Champions League 2", 2243}, {"AFC Champions", 2200},
        {"Champions League", 2}, {"Youth League", 2}, {"Europa League", 2310}, {"Conference League", 20296},
        {"Libertadores", 58}, {"Sul-Americana", 1208}, {"Copa do Mundo", 4},
        {"UEFA Nations League", 2395}, {"CONCACAF Nations League", 2406}, {"Amistoso de Seleções", 53},
        {"Eliminatórias da Copa - América do Sul", 65}, {"Eliminatórias da Copa - Europa", 67}, {"Eliminatórias da Copa - CONCACAF", 64},
        {"Eliminatórias da Copa - Ásia", 62}, {"Eliminatórias da Copa - África", 63}, {"Eliminatórias da Eurocopa", 56},
    };

    /** The international competition's own symbol (ESPN's league logo, the dark one on a dark screen), or "" when it isn't one. */
    static String logo(String competition, boolean dark) {
        // The confederations' own logos (shipped in assets/federations) for the continental national teams' cups
        if (competition.equals("Eurocopa")) return "asset:federations/uefa.png";
        if (competition.equals("Copa América")) return "asset:federations/conmebol.png";
        if (competition.equals("Copa Africana de Nações")) return "asset:federations/caf.png";
        if (competition.contains("Intercontinental")) return "asset:federations/fifa.png";   // ESPN has no logo for it
        for (Object[] row : LOGOS) {
            if (!competition.contains((String) row[0])) continue;
            int id = (Integer) row[1];
            return "https://a.espncdn.com/i/leaguelogos/soccer/" + (dark && !NO_DARK.contains(id) ? "500-dark/" : "500/") + id + ".png";
        }
        return "";
    }

    /** ESPN's league logo ids of the national and state competitions; -1 where ESPN has none (women's, youth, lower divisions). */
    private static final Object[][] LEAGUE_LOGOS = {
        {"Feminin", -1}, {"Fem.", -1}, {"sub-", -1}, {"Messi", -1}, {"Uruguaio (2", -1},
        {"Brasileirão - Série A", 85}, {"Brasileirão - Série B", 2299}, {"Copa do Brasil", 528}, {"Carioca", 2265}, {"Paulista", 2322},
        {"Inglês (2", 24}, {"Inglês (3", 25}, {"Inglês (4", 26}, {"Copa da Liga Inglesa", 41}, {"Inglês", 23},
        {"Copa do Rei", 80}, {"Espanhol", 15}, {"Copa Itália", 2192}, {"Italiano (2", 99}, {"Italiano", 12}, {"Alemão (2", 97}, {"Copa da Alemanha", 2061}, {"Alemão", 10},
        {"Francês", 9}, {"Português", 14}, {"Taça da Liga", 14}, {"MLS", 19}, {"NWSL", 2323}, {"Argentino", 1}, {"Uruguaio", 1592}, {"Peruano", 1813},
        {"Liga Expansion", 2306}, {"Mexicano", 22}, {"Saudita", 2488}, {"Turco", 18}, {"Neerlandês (2", 105}, {"Neerlandês", 11}, {"Belga", 6},
        {"Escocês", 45}, {"Grego", 98}, {"Russo", 106}, {"Suíço", 17}, {"Sueco", 16}, {"Chinês", 2350},
        {"Australiano", 1308}, {"Japonês", 2199}, {"Supercopa Argentina", 2343}, {"Copa Argentina", 2320}, {"Copa da Inglaterra", 40},
    };
    /** The logos ESPN has no dark version of. */
    private static final Set<Integer> NO_DARK = new HashSet<>(java.util.Arrays.asList(99, 97, 98, 17, 16, 2406));

    /** The league's own symbol, for a national or state competition (the international ones have theirs in logo()); "" when there is none. */
    static String leagueLogo(String competition, boolean dark) {
        for (Object[] row : LEAGUE_LOGOS) {
            if (!competition.contains((String) row[0])) continue;
            int id = (Integer) row[1];
            if (id < 0) return "";
            return "https://a.espncdn.com/i/leaguelogos/soccer/" + (dark && !NO_DARK.contains(id) ? "500-dark/" : "500/") + id + ".png";
        }
        return "";
    }

    /** A flat flag (flagcdn.com) of the competition's country, for the national and state ones; "" for the rest. */
    static String flagImage(String competition) {
        if (!logo(competition, false).isEmpty()) return "";
        String code = "";
        if (competition.contains("Escoc")) {
            code = "gb-sct";
        } else if (competition.contains("Ingl")) {
            code = "gb-eng";
        } else {
            for (String[] f : FLAGS) {
                if (!competition.contains(f[0])) continue;
                switch (f[1]) {
                    case "SA": case "NA": case "AS": case "WORLD": case "EU": break;
                    case "SA_AR": code = "sa"; break;
                    default: code = f[1].toLowerCase(Locale.ROOT);
                }
                break;
            }
        }
        return code.isEmpty() ? "" : "https://flagcdn.com/w80/" + code + ".png";
    }

    private static String regional(String code) {
        StringBuilder sb = new StringBuilder();
        for (char c : code.toCharArray()) sb.appendCodePoint(0x1F1E6 + c - 'A');
        return sb.toString();
    }

    private static final String[] ORDER = {"Brasileirão - Série A", "Copa do Brasil", "Libertadores", "Sul-Americana", "Brasileir",
        "Champions League", "Europa League", "Conference League", "Ingl", "Espanhol", "Italiano", "Alem", "Franc", "Portugu", "Argentino", "Uruguaio", "MLS",
        "Eliminat", "Nations League", "Amistoso", "Copa", "Campeonato"};

    /** The Brasileirão's Série A: always the first competition in the Futebol tab's lists. */
    static boolean isBrasileirao(String competition) {
        return competition.startsWith("Brasileirão - Série A");
    }

    /** The Czech league: always the last competition in the Futebol tab's lists (the user's choice), ahead of everything else. */
    static boolean isCzechLeague(String competition) {
        return competition.contains("Tcheco");
    }

    /** Where a competition goes in the list: the ones named first, then the rest A to Z (by the caller), the Czech league always last. */
    static int order(String competition) {
        if (competition.contains("Tcheco")) return Integer.MAX_VALUE;
        for (int i = 0; i < ORDER.length; i++) if (competition.contains(ORDER[i])) return i;
        return ORDER.length;
    }

    /** Whether the Futebol tab shows this competition. */
    static boolean selected(String competition) {
        if (excluded(competition)) return false;
        Map<String, Boolean> c = choices;
        if (c == null) choices = c = Prefs.footballChoices();
        Boolean chosen = c.get(competition);
        if (chosen != null) return chosen;
        // Once the person has picked on the TV, a competition they never saw is off until they turn it on in the picker
        // (where it carries "NOVO"): the list no longer grows by itself.
        if (!c.isEmpty() && !ALWAYS_LISTED.contains(competition)) return false;
        return defaultLeague(competition);
    }

    /**
     * A competition the picker has never had an explicit on/off for: its spot today came only from the regex, not from a
     * choice made on the TV. The picker tags it "NOVO" until the person opens it and flips anything (which, like every
     * toggle there, saves an explicit choice for everything on screen, this one included).
     */
    static boolean undecided(String competition) {
        Map<String, Boolean> c = choices;
        if (c == null) choices = c = Prefs.footballChoices();
        return !c.containsKey(competition) && !ALWAYS_LISTED.contains(competition);
    }

    private static volatile Map<String, Boolean> choices;

    /** What the picker saved: each competition on or off. Kept also for the ones not on today's list. */
    static void choose(Map<String, Boolean> picks) {
        Map<String, Boolean> c = new HashMap<>(Prefs.footballChoices());
        c.putAll(picks);
        choices = c;
        Prefs.setFootballChoices(c);
    }

    static String today() {
        return dateKey(System.currentTimeMillis());
    }

    /** Tomorrow's date key in Brasília time (changes by itself at midnight). */
    static String tomorrow() {
        return dateKey(System.currentTimeMillis() + 24 * 3_600_000L);
    }

    private static String dateKey(long at) {
        SimpleDateFormat f = new SimpleDateFormat("yyyy-MM-dd", Locale.US);
        f.setTimeZone(BRASILIA);
        return f.format(at);
    }

    // MARK: - Fetching

    /** Called when the home screen shows and every 15 s: fetches only what is old, on a background thread. */
    void refreshIfStale() {
        long now = System.currentTimeMillis();
        if (busy) {
            if (now - busySince < STUCK_MS) return;
            // Stuck (the grid froze for hours once, with nothing in the log): say where, and start again on a new thread
            Thread t = busyThread;
            StringBuilder sb = new StringBuilder("football: refresh stuck for " + (now - busySince) / 1000 + " s, starting again");
            if (t != null) for (StackTraceElement s : t.getStackTrace()) sb.append("\n  at ").append(s);
            AppLog.w(sb.toString());
            if (t != null) t.interrupt();
            LOADER = Executors.newSingleThreadExecutor();
            busy = false;
        }
        boolean today = now - todayAt > TODAY_EVERY && now - siteFailedAt > 60_000;
        boolean week = now - weekAt > WEEK_EVERY && now - siteFailedAt > 60_000;
        boolean scores = scoresDue(now);
        boolean past = now - pastAt > PAST_EVERY && now - siteFailedAt > 60_000;
        if (!today && !week && !scores && !past) return;
        busy = true;
        busySince = now;
        final int run = ++runs;
        final boolean cold = scoresAt == 0;
        LOADER.execute(() -> {
            busyThread = Thread.currentThread();
            try {
                try {
                    if (today) {
                        loadDay(TODAY);
                        todayAt = System.currentTimeMillis();
                    }
                    if (cold && todayAt != 0) {      // the first answer: today's list and its scores, before the rest of the week is read
                        rebuild();
                        notifyListeners();
                        scoresNow(false);
                    }
                    if (week) {
                        loadDays(YESTERDAY, DAYS.length, TODAY);
                        weekAt = System.currentTimeMillis();
                    }
                    rebuild();
                    notifyListeners();
                    if (past) {     // the days before yesterday: results only, so a few times a day is enough
                        loadDays(0, YESTERDAY, -1);
                        pastAt = System.currentTimeMillis();
                        rebuild();
                        notifyListeners();
                    }
                } catch (IOException | org.json.JSONException e) {
                    siteFailedAt = System.currentTimeMillis();
                    AppLog.w("football: " + e.getMessage());
                }
                if (todayAt != 0 && (scores || week || past)) scoresNow(week || past || cold);
                loadFixtures();
                notifyListeners();
            } finally {
                if (run == runs) {
                    busy = false;
                    busyThread = null;
                }
            }
        });
    }

    /** Reads the scoreboards (today's only, or the whole week's with `wide`) and lists the games again. */
    private void scoresNow(boolean wide) {
        try {
            fetchScores(wide);
            scoreNote = "";
        } catch (IOException e) {
            scoresFailedAt = System.currentTimeMillis();
            scoreNote = "Placar indisponível agora (" + e.getMessage() + ")";
            AppLog.w("football scores: " + e.getMessage());
        }
        rebuild();
        notifyListeners();
    }

    /** Reads futnatv's days from..to-1 (but `skip`), four at a time: one after another they took a minute. */
    private void loadDays(int from, int to, int skip) throws IOException, org.json.JSONException {
        ExecutorService four = Executors.newFixedThreadPool(4);
        List<java.util.concurrent.Future<Exception>> jobs = new ArrayList<>();
        for (int i = from; i < to; i++) {
            if (i == skip) continue;
            final int day = i;
            jobs.add(four.submit(new java.util.concurrent.Callable<Exception>() {
                @Override public Exception call() {
                    try {
                        loadDay(day);
                        return null;
                    } catch (IOException | org.json.JSONException e) {
                        return e;
                    }
                }
            }));
        }
        Exception first = null;
        for (java.util.concurrent.Future<Exception> job : jobs) {
            try {
                Exception e = job.get(60, java.util.concurrent.TimeUnit.SECONDS);
                if (e != null && first == null) first = e;
            } catch (InterruptedException | java.util.concurrent.ExecutionException ignored) {
            } catch (java.util.concurrent.TimeoutException late) {      // that day keeps what it had
                job.cancel(true);
                if (first == null) first = new IOException("futnatv: a day took over a minute");
            }
        }
        four.shutdownNow();
        if (first instanceof IOException) throw (IOException) first;
        if (first instanceof org.json.JSONException) throw (org.json.JSONException) first;
    }

    /** The scoreboard: every minute while a game runs or is about to start or just ended; every 15 minutes otherwise. */
    private boolean scoresDue(long now) {
        if (todayAt == 0 || now - scoresFailedAt < 2 * 60_000L) return false;
        boolean around = false;
        for (Game g : all) {
            if (g.status == LIVE || (g.start - now < 10 * 60_000L && now - g.start < GAME_MS + 30 * 60_000L && g.status != FINISHED)) {
                around = true;
                break;
            }
        }
        return now - scoresAt > (around ? LIVE_EVERY : IDLE_EVERY);
    }

    private void loadDay(int index) throws IOException, org.json.JSONException {
        String html = get(SITE + DAYS[index]);
        String marker = "window.__FUTNATV_INITIAL_SCHEDULE__=";
        int at = html.indexOf(marker);
        if (at < 0) throw new IOException("futnatv: schedule not found");
        int end = html.indexOf("</script>", at);
        String json = html.substring(at + marker.length(), end).trim();
        if (json.endsWith(";")) json = json.substring(0, json.length() - 1);
        JSONObject root = new JSONObject(json);
        String key = root.optString("dateKey", "");
        JSONArray days = root.getJSONObject("payload").getJSONArray("schedule");
        if (days.length() == 0) {      // a day with nothing listed: nothing to add, and the days after it still load
            if (!key.isEmpty()) {
                synchronized (byDate) {
                    byDate.put(key, new ArrayList<Game>());
                }
            }
            return;
        }
        JSONObject day = days.getJSONObject(0);
        for (int i = 0; i < days.length(); i++) if (key.equals(days.getJSONObject(i).optString("key"))) day = days.getJSONObject(i);
        if (key.isEmpty()) key = day.optString("key", "");
        JSONArray rows = day.getJSONArray("games");
        List<Game> list = new ArrayList<>();
        for (int i = 0; i < rows.length(); i++) {
            JSONObject r = rows.getJSONObject(i);
            Game g = new Game();
            g.date = key;
            g.time = r.optString("time", "");
            g.competition = r.optString("competition", "").trim();
            g.round = r.optString("round", "").trim();
            g.home = r.optString("home", "").trim();
            g.away = r.optString("away", "").trim();
            g.broadcast = cleanBroadcast(r.optString("broadcast", "").trim());
            g.youtubeUrl = r.optString("youtubeUrl", "");
            g.start = parseStart(key, g.time);
            g.broadcast = fixBroadcast(g.date, g.home, g.away, g.broadcast);
            if (g.start == 0 || g.home.isEmpty()) continue;
            if (g.competition.contains("Carioca") && g.competition.contains("4")) continue;    // the fourth division isn't shown
            list.add(g);
        }
        synchronized (byDate) {
            byDate.put(key, list);
        }
    }

    /**
     * Games whose channel futnatv gets wrong or leaves out (checked by hand, one game each): date, home, away as the app shows
     * them (futnatv's names, or ESPN's for a game futnatv doesn't list), and the channel that shows it. Remove an entry once
     * futnatv is right.
     */
    private static final String[][] BROADCAST_FIXES = {
            {"2026-12-05", "Bayer Leverkusen", "B. M'gladbach", "YouTube (SportyNet)"},
            {"2026-12-05", "Manchester United", "Coventry City", "YouTube (CazéTV)"},
    };

    /** The channel from futnatv, or the one BROADCAST_FIXES gives for this game. */
    static String fixBroadcast(String date, String home, String away, String broadcast) {
        for (String[] f : BROADCAST_FIXES) {
            if (f[0].equals(date) && f[1].equals(home) && f[2].equals(away)) return f[3];
        }
        return broadcast;
    }

    /** "2026-10-25" and "21h30" in Brasília time. */
    private static long parseStart(String date, String time) {
        try {
            String[] t = time.toLowerCase(Locale.ROOT).split("h");
            SimpleDateFormat f = new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US);
            f.setTimeZone(BRASILIA);
            return f.parse(date + " " + t[0].trim() + ":" + (t.length > 1 && !t[1].trim().isEmpty() ? t[1].trim() : "00")).getTime();
        } catch (java.text.ParseException | RuntimeException e) {
            return 0;
        }
    }

    // MARK: - ESPN's scoreboard (scores, minutes, scorers, crests)

    /** One game of ESPN's scoreboard. */
    private static final class Ev {
        long start;
        String homeName = "", awayName = "", homeLogo = "", awayLogo = "", homeId = "", awayId = "";
        int homeScore = -1, awayScore = -1, state = UPCOMING;
        String minute = "";
        String league = "";     // the competition's name, for the games read from a league's own scoreboard
        String group = "";      // the game's group in a national teams' competition ("Group A1"), when ESPN names one
        int round;              // TheSportsDB's round and season ("2026-2027"), for the Czech league
        String season = "";
        Set<String> homeWords, awayWords;
        List<Goal> goals = new ArrayList<>();
    }

    /**
     * The leagues whose every game is listed, also those futnatv.net leaves out (it only lists the ones shown on Brazilian
     * TV): ESPN's league id and the name futnatv.net gives that competition. Those games say "Sem transmissão".
     */
    static final String FRIENDLY = "Amistoso de Seleções";
    private static final String[][] FULL_LEAGUES = {
        {"ned.1", "Campeonato Neerlandês"}, {"por.1", "Campeonato Português"}, {"eng.1", "Campeonato Inglês"},
        {"esp.1", "Campeonato Espanhol"}, {"ita.1", "Campeonato Italiano"}, {"ger.1", "Campeonato Alemão"},
        {"fra.1", "Campeonato Francês"}, {"bel.1", "Campeonato Belga"}, {"tur.1", "Campeonato Turco"},
        {"sco.1", "Campeonato Escocês"}, {"swe.1", "Campeonato Sueco"}, {"den.1", "Campeonato Dinamarquês"},
        {"caf.nations", "Copa Africana de Nações"}, {"conmebol.america", "Copa América"}, {"uefa.euro", "Eurocopa"},
        {"bra.3", "Brasileirão - Série C"}, {"bra.4", "Brasileirão - Série D"},
        // National teams: the Nations Leagues, the friendlies of the main teams and the World Cup and Euro qualifiers
        {"uefa.nations", "UEFA Nations League"}, {"fifa.friendly", FRIENDLY},
        {"fifa.worldq.conmebol", "Eliminatórias da Copa - América do Sul"}, {"fifa.worldq.uefa", "Eliminatórias da Copa - Europa"},
        {"fifa.worldq.concacaf", "Eliminatórias da Copa - CONCACAF"}, {"fifa.worldq.afc", "Eliminatórias da Copa - Ásia"},
        {"fifa.worldq.caf", "Eliminatórias da Copa - África"}, {"uefa.euroq", "Eliminatórias da Eurocopa"},
    };

    /** The national teams whose friendlies are listed (ESPN's names, normalized): a game with one of them. */
    private static final Set<String> MAIN_NATIONS = new HashSet<>(Arrays.asList(
            "brazil", "argentina", "france", "england", "spain", "germany", "portugal", "italy", "netherlands", "belgium", "croatia",
            "uruguay", "colombia", "mexico", "united states", "japan", "south korea", "morocco", "senegal", "switzerland", "denmark",
            "chile", "ecuador", "paraguay", "peru", "canada", "australia", "nigeria", "egypt", "sweden", "norway", "austria", "poland",
            "ukraine", "turkiye", "turkey", "serbia", "scotland", "wales", "czechia", "venezuela", "algeria", "ivory coast", "cameroon",
            "iran", "saudi arabia", "ghana", "tunisia", "costa rica", "bolivia", "south africa", "mali", "panama", "jamaica",
            "russia", "qatar", "iraq", "united arab emirates", "jordan", "uzbekistan", "china", "new zealand", "dr congo", "cape verde", "burkina faso"));

    /** Whether the team (in Portuguese or in ESPN's English) is one of the main national teams. */
    private static boolean mainNation(String name) {
        String key = normalize(name);
        String english = ALIAS_MAP.get(key);
        return MAIN_NATIONS.contains(english != null ? normalize(english) : key);
    }

    /** Whether the competition is a national teams' one (its team names are ESPN's English ones, shown in Portuguese). */
    private static boolean nationsLeague(String name) {
        return name.equals(FRIENDLY) || name.startsWith("Eliminat") || name.contains("Nations League");
    }

    /** Competitions the user doesn't want, by exact name: their games are dropped, so they show nowhere (games, picker, tables). */
    private static final Set<String> EXCLUDED = new HashSet<>(Arrays.asList(
            "Campeonato Carioca (3ª div.)", "Copa Paraíba", "Campeonato Peruano", "Copa da Liga do Peru", "Campeonato Suíço",
            "Campeonato Grego", "Campeonato Japonês", "Campeonato Chinês", "UEFA Nations League - C", "UEFA Nations League - D",
            "CONCACAF Nations League",
            "Central American Cup", "Caribbean Cup", "Campeonato Brasiliense (2ª div.)", "Copa Santa Catarina",
            "Taça Fares Lopes", "Campeonato Russo", "Campeonato Sérvio", "Campeonato Alemão (2ª div.)",
            "Campeonato Inglês (2ª div.)", "Campeonato Inglês (4ª div.)", "Campeonato Italiano (2ª div.)",
            "Campeonato Neerlandês (2ª div.)", "Copa da Liga Escocesa", "Copa da Rússia", "Campeonato Uruguaio (2ª div.)",
            "AFC Champions League 2", "Campeonato Egípcio", "Campeonato Australiano",
            "Campeonato Carioca (4ª div.)", "Copa Paraná", "Liga dos Campeões da AFC 2", "Campeonato Inglês (3ª div.)",
            "Copa da Rainha", "Campeonato Italiano (3ª div.)", "UEFA Nations League - B",
            "Supercopa Saudita", "Supercopa Catar-Emirados Árabes"));
    /** The games of FULL_LEAGUES, by start; each fetch replaces the ones inside the days it asked for. */
    private final List<Ev> leagueEvents = new ArrayList<>();

    /** Reads the leagues' scoreboards for the days (yyyyMMdd): ESPN answers one day per request. */
    private void fetchLeagues(final List<String> dates, long fromMs, long toMs, boolean onlyActive) {
        final Map<String, List<Ev>> fresh = new HashMap<>();     // by league; a league that failed on any day keeps what it had
        // Between the big refreshes only the leagues with a game near this hour are asked (the rest cannot have changed)
        final Set<String> active = new HashSet<>();
        long now = System.currentTimeMillis();
        boolean known = false;
        synchronized (leagueEvents) {
            known = !leagueEvents.isEmpty();
            for (Ev e : leagueEvents) if (e.start > now - 4 * 3_600_000L && e.start < now + 3 * 3_600_000L) active.add(e.league);
        }
        List<java.util.concurrent.Future<?>> jobs = new ArrayList<>();
        ExecutorService pool4 = Executors.newFixedThreadPool(8);
        // The national teams' competitions look two weeks ahead (their dates are announced early): the days after `dates` too
        final List<String> farDates = new ArrayList<>(dates);
        final long farTo = toMs + 10 * 24 * 3_600_000L;
        if (!onlyActive) {
            SimpleDateFormat dayKey = new SimpleDateFormat("yyyyMMdd", Locale.US);
            dayKey.setTimeZone(BRASILIA);
            for (long t = toMs; t < farTo; t += 24 * 3_600_000L) farDates.add(dayKey.format(t));
        }
        final Map<String, Long> windowEnd = new HashMap<>(), windowStart = new HashMap<>();
        for (final String[] league : FULL_LEAGUES) {
            if (onlyActive && known && !active.contains(league[1])) continue;
            final boolean far = !onlyActive && nationsLeague(league[1]);
            windowEnd.put(league[1], far ? farTo : toMs);
            jobs.add(pool4.submit(new Runnable() {
                @Override public void run() {
                    List<Ev> got = new ArrayList<>();
                    try {
                        for (String date : far ? farDates : dates) {
                            for (Ev e : readScores(LEAGUE_SCORES + league[0] + "/scoreboard?limit=300&dates=" + date)) {
                                e.league = league[1];
                                if (league[1].equals(FRIENDLY) && !mainNation(e.homeName) && !mainNation(e.awayName)) continue;
                                got.add(e);
                            }
                        }
                        synchronized (fresh) {
                            fresh.put(league[1], got);
                        }
                    } catch (IOException e) {
                        AppLog.w("football league " + league[0] + ": " + e.getMessage());
                    }
                }
            }));
        }
        // The Czech league: ESPN has no scoreboard for it. TheSportsDB's free key gives one last and one next game, so their
        // rounds are read whole (with the score of a game in play); only the games inside the days asked are kept, since the
        // merge below replaces those days alone.
        // (alongside the others: when TheSportsDB is slow it must not hold up every other league's scores)
        // Only around a Czech game futnatv.net lists (3 h before to 4 h after its start): TheSportsDB refuses an address that
        // asks it too often, and that game is the one shown with a score.
        boolean czechGame = false;
        // A Czech game of the last days still without its score (the app started after it): its round is read once, on a
        // full refresh (a round that has ended is kept on disk, so asking again costs nothing)
        final Set<Integer> czechMissing = new java.util.TreeSet<>();
        java.util.regex.Pattern roundNumber = java.util.regex.Pattern.compile("^(\\d+)ª Rodada$");
        for (Game g : all) {
            if (!g.competition.equals(CZECH)) continue;
            if (g.start > now - 4 * 3_600_000L && g.start < now + 3 * 3_600_000L) czechGame = true;
            java.util.regex.Matcher m = roundNumber.matcher(g.round);
            if (!onlyActive && g.homeGoals < 0 && g.start < now - 2 * 3_600_000L && g.start >= now - 8 * 24 * 3_600_000L && m.find()) {
                czechMissing.add(Integer.parseInt(m.group(1)));
            }
        }
        if ((czechGame || !czechMissing.isEmpty()) && !dbRefused()) {
            // the days before yesterday too when a round is read for them (the merge below replaces the same days)
            final long czFrom = czechMissing.isEmpty() ? fromMs : Math.min(fromMs, now - 8 * 24 * 3_600_000L), czTo = toMs;
            windowStart.put(CZECH, czFrom);
            jobs.add(pool4.submit(new Runnable() {
                @Override public void run() {
                    try {
                        List<Ev> ends = new ArrayList<>();
                        ends.addAll(readDbEvents(DB + "eventspastleague.php?id=" + CZECH_ID, CZECH));
                        ends.addAll(readDbEvents(DB + "eventsnextleague.php?id=" + CZECH_ID, CZECH));
                        Set<String> rounds = new java.util.LinkedHashSet<>();
                        for (Ev e : ends) if (e.round > 0 && !e.season.isEmpty()) rounds.add(e.season + "/" + e.round);
                        if (!czechMissing.isEmpty()) {
                            String season = "";
                            for (Ev e : ends) if (!e.season.isEmpty()) season = e.season;
                            if (season.isEmpty()) {
                                Calendar c = Calendar.getInstance(BRASILIA);
                                int y = c.get(Calendar.YEAR);
                                season = c.get(Calendar.MONTH) >= Calendar.JULY ? y + "-" + (y + 1) : (y - 1) + "-" + y;
                            }
                            for (int r : czechMissing) rounds.add(season + "/" + r);
                        }
                        List<Ev> all = new ArrayList<>(ends);
                        for (String r : rounds) {
                            String[] sr = r.split("/");
                            all.addAll(czechRound(sr[0], Integer.parseInt(sr[1])));
                        }
                        List<Ev> got = new ArrayList<>();
                        Set<String> seen = new HashSet<>();
                        for (int i = all.size() - 1; i >= 0; i--) {     // the rounds' copy (read last) wins over the lists'
                            Ev e = all.get(i);
                            if (e.start < czFrom || e.start >= czTo || !seen.add(e.homeName + "|" + e.awayName + "|" + e.start)) continue;
                            got.add(e);
                        }
                        synchronized (fresh) {
                            fresh.put(CZECH, got);
                        }
                    } catch (IOException | org.json.JSONException e) {
                        AppLog.w("football czech: " + e.getMessage());
                    }
                }
            }));
        }
        // A league that hasn't answered in 15 s (a slow server) keeps what it had: the others' scores don't wait for it
        long deadline = System.currentTimeMillis() + 15_000L;
        for (java.util.concurrent.Future<?> job : jobs) {
            try {
                job.get(Math.max(1, deadline - System.currentTimeMillis()), java.util.concurrent.TimeUnit.MILLISECONDS);
            } catch (InterruptedException | java.util.concurrent.ExecutionException ignored) {
                // that league keeps what it had
            } catch (java.util.concurrent.TimeoutException late) {
                job.cancel(true);
            }
        }
        pool4.shutdownNow();
        final Map<String, List<Ev>> answered;
        synchronized (fresh) {
            answered = new HashMap<>(fresh);       // a league finishing late can't change what is merged now
        }
        synchronized (leagueEvents) {
            leagueEvents.removeIf(e -> answered.containsKey(e.league) && e.start >= (windowStart.containsKey(e.league) ? windowStart.get(e.league) : fromMs)
                    && e.start < (windowEnd.containsKey(e.league) ? windowEnd.get(e.league) : toMs));
            for (List<Ev> got : answered.values()) leagueEvents.addAll(got);
            long limit = System.currentTimeMillis() - 9 * 24 * 3_600_000L;
            leagueEvents.removeIf(e -> e.start < limit);
        }
    }

    private static final String DB = "https://www.thesportsdb.com/api/v1/json/123/", CZECH = "Campeonato Tcheco", CZECH_ID = "4631";
    /**
     * The Czech rounds whose every game has ended, as TheSportsDB gave them, by "season/round": they never change, so they
     * are kept in memory and in files (a restart or an update doesn't ask for them again).
     */
    private static final Map<String, String> CZECH_ROUNDS = new HashMap<>();
    private static volatile java.io.File czechDir;
    private static final Object DB_PACE = new Object();
    private static long dbAskedAt, dbRefusedUntil;

    /**
     * Every request to TheSportsDB waits its turn, 2.5 s apart: its free key refuses bursts, and the crests, the Czech scores
     * and the Czech table all ask it. After a "429" nothing is asked for half an hour (the request fails at once): an address
     * that keeps asking while refused stays refused, for days.
     */
    private static void paceDb() throws IOException {
        if (dbRefused()) throw new IOException("TheSportsDB refused (429): paused");
        synchronized (DB_PACE) {
            long wait = dbAskedAt + 2500 - System.currentTimeMillis();
            if (wait > 0) {
                try {
                    Thread.sleep(wait);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException("interrupted");
                }
            }
            dbAskedAt = System.currentTimeMillis();
        }
    }

    private static void dbAnswered(int code) {
        if (code == 429) {
            synchronized (DB_PACE) {
                dbRefusedUntil = System.currentTimeMillis() + 30 * 60_000L;
            }
        }
    }

    private static boolean dbRefused() {
        synchronized (DB_PACE) {
            return System.currentTimeMillis() < dbRefusedUntil;
        }
    }

    /**
     * One whole round of the Czech league (asked once it has ended). The free key answers "429" to a burst: the rounds not
     * kept yet are asked 2.5 s apart (the table's first time takes about half a minute, then it is instant).
     */
    private static List<Ev> czechRound(String season, int round) throws IOException, org.json.JSONException {
        String key = season + "/" + round, json;
        synchronized (CZECH_ROUNDS) {
            json = CZECH_ROUNDS.get(key);
        }
        java.io.File dir = czechDir, file = dir == null ? null : new java.io.File(dir, season + "-" + round + ".json");
        if (json == null && file != null && file.isFile()) {
            try {
                json = new String(java.nio.file.Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
                synchronized (CZECH_ROUNDS) {
                    CZECH_ROUNDS.put(key, json);
                }
            } catch (IOException e) {
                json = null;
            }
        }
        boolean cached = json != null;
        if (!cached) json = get(DB + "eventsround.php?id=" + CZECH_ID + "&r=" + round + "&s=" + season);
        List<Ev> got = readDbJson(json, CZECH);
        if (!cached) {
            boolean over = !got.isEmpty();
            for (Ev e : got) if (e.state != FINISHED) over = false;
            if (over) {
                synchronized (CZECH_ROUNDS) {
                    CZECH_ROUNDS.put(key, json);
                }
                if (file != null) {
                    try {
                        dir.mkdirs();
                        java.nio.file.Files.write(file.toPath(), json.getBytes(StandardCharsets.UTF_8));
                    } catch (IOException e) {
                        AppLog.w("football czech round " + key + ": " + e.getMessage());
                    }
                }
            }
        }
        return got;
    }

    /** TheSportsDB's events of a league as scoreboard events: status words (NS, 1H, HT, 2H, FT...) become the game's state. */
    private static List<Ev> readDbEvents(String url, String league) throws IOException, org.json.JSONException {
        return readDbJson(get(url), league);
    }

    private static List<Ev> readDbJson(String json, String league) throws org.json.JSONException {
        List<Ev> out = new ArrayList<>();
        JSONArray events = new JSONObject(json).optJSONArray("events");
        for (int i = 0; events != null && i < events.length(); i++) {
            JSONObject o = events.getJSONObject(i);
            Ev e = new Ev();
            e.start = parseUtc(o.optString("strTimestamp", ""));
            e.homeName = o.optString("strHomeTeam");
            e.awayName = o.optString("strAwayTeam");
            if (e.start == 0 || e.homeName.isEmpty() || e.awayName.isEmpty()) continue;
            e.homeId = "db" + o.optString("idHomeTeam");
            e.awayId = "db" + o.optString("idAwayTeam");
            e.homeLogo = o.optString("strHomeTeamBadge", "");
            e.awayLogo = o.optString("strAwayTeamBadge", "");
            if (!e.homeLogo.isEmpty() && !e.homeLogo.endsWith("/small")) e.homeLogo += "/small";
            if (!e.awayLogo.isEmpty() && !e.awayLogo.endsWith("/small")) e.awayLogo += "/small";
            String st = o.optString("strStatus", "").trim();
            String u = st.toUpperCase(Locale.ROOT);
            boolean done = u.equals("FT") || u.equals("AET") || u.equals("PEN") || u.contains("FINISHED");
            boolean idle = u.isEmpty() || u.equals("NS") || u.contains("NOT STARTED");
            boolean off = u.equals("PST") || u.equals("CANC") || u.equals("ABD") || u.contains("POSTPONED") || u.contains("CANCEL");
            e.state = off ? POSTPONED : done ? FINISHED : idle ? UPCOMING : LIVE;
            if (e.state == LIVE) {
                String progress = o.optString("strProgress", "").trim();
                e.minute = u.equals("HT") ? "Intervalo" : !progress.isEmpty() && !progress.equals("0") ? progress + "'" : u.equals("2H") ? "2º tempo" : "1º tempo";
            }
            if (e.state != UPCOMING && e.state != POSTPONED) {
                e.homeScore = o.optInt("intHomeScore", -1);
                e.awayScore = o.optInt("intAwayScore", -1);
                if (o.isNull("intHomeScore")) e.homeScore = e.awayScore = -1;
            }
            e.league = league;
            e.round = o.optInt("intRound", 0);
            e.season = o.optString("strSeason", "");
            e.homeWords = tokens(e.homeName);
            e.awayWords = tokens(e.awayName);
            out.add(e);
        }
        return out;
    }

    /** Fetches today's scoreboard (and the neighbor day around midnight), or with `wide` the whole week's too. */
    private void fetchScores(boolean wide) throws IOException {
        Calendar c = Calendar.getInstance(BRASILIA);
        int hour = c.get(Calendar.HOUR_OF_DAY);
        List<String> dates = new ArrayList<>();
        // Wide: the week ahead, and the week behind (the scores of the past results) a few times a day.
        boolean behind = wide && System.currentTimeMillis() - pastScoresAt > PAST_EVERY;
        int from = wide ? (behind ? -7 : -1) : (hour < 6 ? -1 : 0), to = wide ? 7 : (hour >= 18 ? 1 : 0);
        SimpleDateFormat f = new SimpleDateFormat("yyyyMMdd", Locale.US);
        f.setTimeZone(BRASILIA);
        for (int d = from; d <= to; d++) {
            Calendar day = Calendar.getInstance(BRASILIA);
            day.add(Calendar.DAY_OF_YEAR, d);
            dates.add(f.format(day.getTime()));
        }
        IOException failure = null;
        for (String date : dates) {
            try {
                List<Ev> events = readScores(SCORES + date);
                for (String league : EXTRA_LEAGUES) {      // the cups the general scoreboard leaves out
                    try {
                        events.addAll(readScores(LEAGUE_SCORES + league + "/scoreboard?dates=" + date));
                    } catch (IOException ignored) {
                    }
                }
                synchronized (espn) {
                    espn.put(date, events);
                }
            } catch (IOException e) {
                failure = e;
            }
        }
        // The leagues' own games (the ones futnatv.net leaves out): yesterday to three days ahead, enough for the lists
        int lFrom = wide ? -1 : from, lTo = wide ? 3 : to;
        List<String> leagueDates = new ArrayList<>();
        for (int d = lFrom; d <= lTo; d++) {
            Calendar day = Calendar.getInstance(BRASILIA);
            day.add(Calendar.DAY_OF_YEAR, d);
            leagueDates.add(f.format(day.getTime()));
        }
        Calendar start = Calendar.getInstance(BRASILIA), end = Calendar.getInstance(BRASILIA);
        start.add(Calendar.DAY_OF_YEAR, lFrom);
        start.set(Calendar.HOUR_OF_DAY, 0);
        start.set(Calendar.MINUTE, 0);
        end.add(Calendar.DAY_OF_YEAR, lTo + 1);
        end.set(Calendar.HOUR_OF_DAY, 0);
        end.set(Calendar.MINUTE, 0);
        fetchLeagues(leagueDates, start.getTimeInMillis(), end.getTimeInMillis(), !wide);
        // The crests' name lists come after the scores, in the background: dozens of requests that must not hold the scores back
        if (portugueseCrests == null) readSavedCrestNames();      // kept from an earlier run, for good: a crest never changes
        if ((portugueseCrests == null || crestNamesStale) && !crestListsLoading) {      // stale (a month): asked again, to add the new clubs
            crestNamesStale = false;
            crestListsLoading = true;
            CREST_FINDER.execute(new Runnable() {
                @Override public void run() {
                    try {
                        loadPortugueseCrests();
                        saveCrestNames();
                    } finally {
                        crestListsLoading = false;
                    }
                    if (portugueseCrests != null) {
                        LOADER.execute(new Runnable() {
                            @Override public void run() {
                                rebuild();
                                notifyListeners();
                            }
                        });
                    }
                }
            });
        }
        scoresAt = System.currentTimeMillis();
        if (behind && failure == null) pastScoresAt = scoresAt;
        Calendar oldest = Calendar.getInstance(BRASILIA);
        oldest.add(Calendar.DAY_OF_YEAR, -8);
        String limit = f.format(oldest.getTime());
        synchronized (espn) {
            espn.keySet().removeIf(k -> k.compareTo(limit) < 0);   // a week and a day back is all that is shown
        }
        List<Ev> merged = new ArrayList<>();
        synchronized (espn) {
            for (List<Ev> day : espn.values()) merged.addAll(day);
        }
        // A league's own scoreboard replaces the general one's copy of the same game.
        Set<String> seen = new HashSet<>();
        List<Ev> own = new ArrayList<>();
        synchronized (leagueEvents) {
            for (Ev e : leagueEvents) if (seen.add(e.homeId + "|" + e.awayId + "|" + e.start)) own.add(e);
        }
        Set<String> ids = new HashSet<>();
        for (Ev e : own) ids.add(e.homeId + "|" + e.awayId);
        Set<String> kept = new HashSet<>();
        for (Iterator<Ev> it = merged.iterator(); it.hasNext(); ) {
            Ev e = it.next();
            boolean twin = false;
            if (ids.contains(e.homeId + "|" + e.awayId)) for (Ev o : own) {
                if (o.homeId.equals(e.homeId) && o.awayId.equals(e.awayId) && Math.abs(o.start - e.start) < 3_600_000L) twin = true;
            }
            if (twin || !kept.add(e.homeId + "|" + e.awayId + "|" + e.start)) it.remove();
        }
        merged.addAll(own);
        Collections.sort(merged, new Comparator<Ev>() {
            @Override public int compare(Ev a, Ev b) { return Long.compare(a.start, b.start); }
        });
        pool = merged.toArray(new Ev[0]);
        if (failure != null && merged.isEmpty()) throw failure;
    }

    private static List<Ev> readScores(String url) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(8000);
        c.setReadTimeout(20000);
        c.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android; TV) FreeMyTV");
        try {
            if (c.getResponseCode() != 200) throw new IOException("ESPN HTTP " + c.getResponseCode());
            try (JsonReader r = new JsonReader(new InputStreamReader(c.getInputStream(), StandardCharsets.UTF_8))) {
                List<Ev> out = new ArrayList<>();
                r.beginObject();
                while (r.hasNext()) {
                    if (r.nextName().equals("events")) {
                        r.beginArray();
                        while (r.hasNext()) {
                            Ev e = readEvent(r);
                            if (e != null) out.add(e);
                        }
                        r.endArray();
                    } else {
                        r.skipValue();
                    }
                }
                r.endObject();
                return out;
            }
        } finally {
            c.disconnect();
        }
    }

    /** A string, or "" for null and anything that isn't one (numbers and booleans read as text). */
    private static String text(JsonReader r) throws IOException {
        JsonToken t = r.peek();
        if (t == JsonToken.STRING || t == JsonToken.NUMBER) return r.nextString();
        if (t == JsonToken.BOOLEAN) return String.valueOf(r.nextBoolean());
        r.skipValue();
        return "";
    }

    private static Ev readEvent(JsonReader r) throws IOException {
        Ev e = new Ev();
        r.beginObject();
        while (r.hasNext()) {
            switch (r.nextName()) {
                case "date":
                    e.start = parseUtc(text(r));
                    break;
                case "status":
                    readStatus(r, e);
                    break;
                case "competitions":
                    r.beginArray();
                    boolean first = true;
                    while (r.hasNext()) {
                        if (first) readCompetition(r, e); else r.skipValue();
                        first = false;
                    }
                    r.endArray();
                    break;
                default:
                    r.skipValue();
            }
        }
        r.endObject();
        if (e.start == 0 || e.homeName.isEmpty() || e.awayName.isEmpty()) return null;
        e.homeWords = tokens(e.homeName);
        e.awayWords = tokens(e.awayName);
        return e;
    }

    private static long parseUtc(String s) {
        try {
            SimpleDateFormat f = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm", Locale.US);
            f.setTimeZone(TimeZone.getTimeZone("UTC"));
            return f.parse(s.length() >= 16 ? s.substring(0, 16) : s).getTime();
        } catch (java.text.ParseException | RuntimeException e) {
            return 0;
        }
    }

    private static void readStatus(JsonReader r, Ev e) throws IOException {
        String clock = "", name = "", state = "", detail = "";
        r.beginObject();
        while (r.hasNext()) {
            String k = r.nextName();
            if (k.equals("displayClock")) {
                clock = text(r);
            } else if (k.equals("type") && r.peek() == JsonToken.BEGIN_OBJECT) {
                r.beginObject();
                while (r.hasNext()) {
                    String t = r.nextName();
                    if (t.equals("name")) name = text(r);
                    else if (t.equals("state")) state = text(r);
                    else if (t.equals("shortDetail")) detail = text(r);
                    else r.skipValue();
                }
                r.endObject();
            } else {
                r.skipValue();
            }
        }
        r.endObject();
        e.state = state.equals("in") ? LIVE : state.equals("post") ? FINISHED : UPCOMING;
        if (name.contains("POSTPONED") || name.contains("CANCEL") || name.contains("SUSPEND") || name.contains("ABANDON")) e.state = POSTPONED;
        if (e.state == LIVE) {
            e.minute = name.contains("HALFTIME") ? "Intervalo" : name.contains("SHOOTOUT") ? "Pênaltis"
                    : !clock.isEmpty() ? clock : detail;
        }
    }

    private static void readCompetition(JsonReader r, Ev e) throws IOException {
        List<String[]> goals = new ArrayList<>();    // {team id, minute, player, type}
        r.beginObject();
        while (r.hasNext()) {
            String k = r.nextName();
            if (k.equals("competitors") && r.peek() == JsonToken.BEGIN_ARRAY) {
                r.beginArray();
                while (r.hasNext()) readCompetitor(r, e);
                r.endArray();
            } else if (k.equals("group") && r.peek() == JsonToken.BEGIN_OBJECT) {
                r.beginObject();
                while (r.hasNext()) {
                    if (r.nextName().equals("name")) e.group = text(r); else r.skipValue();
                }
                r.endObject();
            } else if (k.equals("details") && r.peek() == JsonToken.BEGIN_ARRAY) {
                r.beginArray();
                while (r.hasNext()) readDetail(r, goals);
                r.endArray();
            } else {
                r.skipValue();
            }
        }
        r.endObject();
        for (String[] g : goals) {
            Goal goal = new Goal();
            goal.home = g[0].equals(e.homeId);
            goal.minute = g[1];
            goal.player = g[2];
            goal.kind = g[3].contains("Own") ? "contra" : g[3].contains("Penalty") ? "pen." : "";
            e.goals.add(goal);
        }
    }

    private static void readCompetitor(JsonReader r, Ev e) throws IOException {
        String side = "", score = "", id = "", name = "", logo = "";
        r.beginObject();
        while (r.hasNext()) {
            String k = r.nextName();
            if (k.equals("homeAway")) {
                side = text(r);
            } else if (k.equals("score")) {
                score = text(r);
            } else if (k.equals("team") && r.peek() == JsonToken.BEGIN_OBJECT) {
                r.beginObject();
                while (r.hasNext()) {
                    String t = r.nextName();
                    if (t.equals("id")) id = text(r);
                    else if (t.equals("displayName")) name = text(r);
                    else if (t.equals("logo")) logo = text(r);
                    else r.skipValue();
                }
                r.endObject();
            } else {
                r.skipValue();
            }
        }
        r.endObject();
        int goals = -1;
        try {
            goals = Integer.parseInt(score.trim());
        } catch (NumberFormatException ignored) {
            // no score yet
        }
        if (side.equals("home")) {
            e.homeName = name;
            e.homeId = id;
            e.homeLogo = logo;
            e.homeScore = goals;
        } else if (side.equals("away")) {
            e.awayName = name;
            e.awayId = id;
            e.awayLogo = logo;
            e.awayScore = goals;
        }
    }

    /** A game's event (goal, card, substitution): only the goals are kept, as {team id, minute, player, type}. */
    private static void readDetail(JsonReader r, List<String[]> goals) throws IOException {
        boolean scoring = false;
        String type = "", minute = "", team = "", player = "";
        r.beginObject();
        while (r.hasNext()) {
            String k = r.nextName();
            if (k.equals("scoringPlay")) {
                scoring = text(r).equals("true");
            } else if (k.equals("type") && r.peek() == JsonToken.BEGIN_OBJECT) {
                r.beginObject();
                while (r.hasNext()) {
                    if (r.nextName().equals("text")) type = text(r); else r.skipValue();
                }
                r.endObject();
            } else if (k.equals("clock") && r.peek() == JsonToken.BEGIN_OBJECT) {
                r.beginObject();
                while (r.hasNext()) {
                    if (r.nextName().equals("displayValue")) minute = text(r); else r.skipValue();
                }
                r.endObject();
            } else if (k.equals("team") && r.peek() == JsonToken.BEGIN_OBJECT) {
                r.beginObject();
                while (r.hasNext()) {
                    if (r.nextName().equals("id")) team = text(r); else r.skipValue();
                }
                r.endObject();
            } else if (k.equals("athletesInvolved") && r.peek() == JsonToken.BEGIN_ARRAY) {
                r.beginArray();
                boolean first = true;
                while (r.hasNext()) {
                    if (first && r.peek() == JsonToken.BEGIN_OBJECT) {
                        r.beginObject();
                        while (r.hasNext()) {
                            if (r.nextName().equals("displayName")) player = text(r); else r.skipValue();
                        }
                        r.endObject();
                    } else {
                        r.skipValue();
                    }
                    first = false;
                }
                r.endArray();
            } else {
                r.skipValue();
            }
        }
        r.endObject();
        if (scoring) goals.add(new String[] {team, minute, player, type});
    }

    /** The leagues whose clubs' crests are read by name, for the games the scoreboard leaves out or can't match. */
    private static final String[] CREST_LEAGUES = {"por.1", "fra.1", "fra.2", "eng.1", "eng.2", "esp.1", "esp.2", "ita.1", "ita.2",
            "ger.1", "ger.2", "ned.1", "bel.1", "tur.1", "sco.1", "jpn.1", "gre.1", "rus.1", "nor.1", "aus.1", "ksa.1", "arg.1",
            "mex.1", "uru.1", "bra.1", "bra.2", "usa.1", "ned.2", "eng.3", "eng.4", "den.1", "swe.1", "uefa.nations",
            "fifa.worldq.conmebol", "fifa.worldq.afc", "fifa.worldq.concacaf", "fifa.worldq.caf"};
    /** Leagues ESPN has no team lists for: TheSportsDB's (free test key), by its league name; best effort. */
    private static final String[] CREST_LEAGUES_DB = {"Czech First League", "Egyptian Premier League", "Serbian SuperLiga",
            "Greek Super League", "Swiss Super League", "Chinese Super League"};
    private static volatile Map<Set<String>, String> portugueseCrests;

    /** The clubs' crests (ESPN's team lists of the leagues above), by name; read once. */
    private static void loadPortugueseCrests() {
        Map<Set<String>, String> out = new HashMap<>();
        boolean complete = true;
        for (String league : CREST_LEAGUES) complete &= readCrests(league, out);
        for (String league : CREST_LEAGUES_DB) readCrestsDb(league, out);
        if (complete) {
            Map<Set<String>, String> old = portugueseCrests;
            if (old != null) for (Map.Entry<Set<String>, String> e : old.entrySet()) out.putIfAbsent(e.getKey(), e.getValue());   // what was known stays
            portugueseCrests = out;
        }
    }

    private static void readCrestsDb(String league, Map<Set<String>, String> out) {
        try {
            paceDb();
            HttpURLConnection c = (HttpURLConnection) new URL("https://www.thesportsdb.com/api/v1/json/123/search_all_teams.php?l="
                    + league.replace(" ", "%20")).openConnection();
            c.setConnectTimeout(8000);
            c.setReadTimeout(20000);
            try {
                dbAnswered(c.getResponseCode());
                if (c.getResponseCode() != 200) return;
                StringBuilder sb = new StringBuilder();
                try (java.io.BufferedReader r = new java.io.BufferedReader(new InputStreamReader(c.getInputStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = r.readLine()) != null) sb.append(line);
                }
                JSONArray teams = new JSONObject(sb.toString()).optJSONArray("teams");
                if (teams == null) return;
                for (int i = 0; i < teams.length(); i++) {
                    JSONObject t = teams.getJSONObject(i);
                    String badge = t.optString("strBadge", "");
                    if (!badge.startsWith("https://")) continue;
                    badge += "/small";
                    out.putIfAbsent(tokens(t.optString("strTeam")), badge);
                    String shortName = t.optString("strTeamShort", "");
                    if (!shortName.isEmpty()) out.putIfAbsent(tokens(shortName), badge);
                    for (String alt : t.optString("strTeamAlternate", "").split(",")) {
                        if (!alt.trim().isEmpty()) out.putIfAbsent(tokens(alt.trim()), badge);
                    }
                }
            } finally {
                c.disconnect();
            }
        } catch (IOException | org.json.JSONException e) {
            // best effort: those clubs show no crest
        }
    }

    private static boolean readCrests(String league, Map<Set<String>, String> out) {
        try {
            HttpURLConnection c = (HttpURLConnection) new URL(LEAGUE_SCORES + league + "/teams?limit=50").openConnection();
            c.setConnectTimeout(8000);
            c.setReadTimeout(20000);
            c.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android; TV) FreeMyTV");
            try {
                if (c.getResponseCode() != 200) return false;
                StringBuilder sb = new StringBuilder();
                try (java.io.BufferedReader r = new java.io.BufferedReader(new InputStreamReader(c.getInputStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = r.readLine()) != null) sb.append(line);
                }
                JSONArray teams = new JSONObject(sb.toString()).getJSONArray("sports").getJSONObject(0)
                        .getJSONArray("leagues").getJSONObject(0).getJSONArray("teams");
                for (int i = 0; i < teams.length(); i++) {
                    JSONObject t = teams.getJSONObject(i).getJSONObject("team");
                    JSONArray logos = t.optJSONArray("logos");
                    if (logos == null || logos.length() == 0) continue;
                    String href = logos.getJSONObject(0).getString("href");
                    out.put(tokens(t.optString("displayName")), href);
                    out.put(tokens(t.optString("shortDisplayName")), href);
                }
                return true;
            } finally {
                c.disconnect();
            }
        } catch (IOException | org.json.JSONException e) {
            return false;     // tried again on the next refresh
        }
    }

    /**
     * The crest of a club by name: the same words as one in the lists, or (for a Portuguese competition, whose names are
     * looser) all the words of the shorter name; "" when it isn't known.
     */
    private static String portugueseCrest(String competition, Set<String> words) {
        Map<Set<String>, String> known = portugueseCrests;
        if (known == null || words.isEmpty()) return "";
        String exact = known.get(words);
        if (exact != null) return exact;
        if (!(competition.contains("Portug") || competition.contains("Tcheco") || competition.contains("Uruguaio"))) return "";
        if (nationsLeague(competition)) return "";
        for (Map.Entry<Set<String>, String> e : known.entrySet()) if (similarity(words, e.getKey()) >= 1.0) return e.getValue();
        return "";
    }

    private static final Map<String, String> searchedCrests = new java.util.concurrent.ConcurrentHashMap<>();

    private static final Map<String, Long> searchFailedAt = new java.util.concurrent.ConcurrentHashMap<>();

    /** True when the club was searched already (or failed lately: the service throttles, so it is left alone for ten minutes). */
    private static boolean lookedUp(String club) {
        String key = normalize(club);
        Long failed = searchFailedAt.get(key);
        if (searchedCrests.containsKey(key) || (failed != null && System.currentTimeMillis() - failed < 600_000L)) return true;
        try {
            long missed = Prefs.crestMissAt(missKey(club));
            return missed != 0 && System.currentTimeMillis() - missed < 7L * 24 * 3_600_000L;      // searched in vain, last week
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** A miss is kept under the name searched (the alias, when there is one): a new alias searches again. */
    private static String missKey(String club) {
        String key = normalize(club);
        String alias = ALIAS_MAP.get(key);
        return alias != null ? normalize(alias) : key;
    }

    /** A club's crest already found (this run, or kept on disk); "" when not. Never goes to the network. */
    private static String cachedCrest(String club) {
        String key = normalize(club);
        String known = searchedCrests.get(key);
        if (known != null) return known;
        if (key.isEmpty()) return "";
        try {
            String saved = Prefs.foundCrest(key);
            if (saved != null && !saved.isEmpty()) {
                searchedCrests.put(key, saved);
                return saved;
            }
        } catch (RuntimeException ignored) {
        }
        return "";
    }

    private java.io.File crestNamesFile() {
        return new java.io.File(context.getFilesDir(), "crest-names2.txt");
    }

    /** The clubs' name → crest address list, kept on disk (first line: when it was made; then "words<TAB>address"). */
    private void saveCrestNames() {
        Map<Set<String>, String> names = portugueseCrests;
        if (names == null) return;
        StringBuilder sb = new StringBuilder().append(System.currentTimeMillis()).append('\n');
        for (Map.Entry<Set<String>, String> e : names.entrySet()) {
            sb.append(android.text.TextUtils.join(" ", e.getKey())).append('\t').append(e.getValue()).append('\n');
        }
        try (java.io.FileOutputStream out = new java.io.FileOutputStream(crestNamesFile())) {
            out.write(sb.toString().getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) {
            AppLog.w("crest names: " + e.getMessage());
        }
    }

    private void readSavedCrestNames() {
        java.io.File file = crestNamesFile();
        if (!file.exists()) return;
        try (java.io.BufferedReader r = new java.io.BufferedReader(new InputStreamReader(new java.io.FileInputStream(file), StandardCharsets.UTF_8))) {
            long made = Long.parseLong(r.readLine().trim());
            crestNamesStale = System.currentTimeMillis() - made > 30L * 24 * 3_600_000L;     // used all the same; only refreshed (new clubs added)
            Map<Set<String>, String> out = new HashMap<>();
            String line;
            while ((line = r.readLine()) != null) {
                int tab = line.indexOf('\t');
                if (tab <= 0) continue;
                out.put(new HashSet<>(Arrays.asList(line.substring(0, tab).split(" "))), line.substring(tab + 1));
            }
            if (!out.isEmpty()) portugueseCrests = out;
        } catch (IOException | RuntimeException e) {
            AppLog.w("crest names: " + e.getMessage());
        }
    }

    private static final ExecutorService CREST_FINDER = Executors.newSingleThreadExecutor();
    private static final Set<String> crestQueued = java.util.Collections.synchronizedSet(new HashSet<String>());
    private static volatile long crestsPausedUntil;
    private static volatile boolean crestListsLoading, crestNamesStale;

    /** Looks a club's crest up in the background (never on the loader's thread: the service can be slow), then lists the games again. */
    private void queueCrest(final String club) {
        final String key = normalize(club);
        if (key.isEmpty() || dbRefused() || lookedUp(club) || System.currentTimeMillis() < crestsPausedUntil || !crestQueued.add(key)) return;
        CREST_FINDER.execute(new Runnable() {
            @Override public void run() {
                try {
                    if (System.currentTimeMillis() < crestsPausedUntil) return;
                    if (!searchCrest(club).isEmpty()) {
                        LOADER.execute(new Runnable() {
                            @Override public void run() {
                                rebuild();
                                notifyListeners();
                            }
                        });
                    }
                } finally {
                    crestQueued.remove(key);
                }
            }
        });
    }

    /** A club's crest from TheSportsDB's team search (football only, same words as the name); "" when not found. Remembered, misses too. */
    private static String searchCrest(String club) {
        String key = normalize(club);
        searchFailedAt.put(key, System.currentTimeMillis());
        try {
            Thread.sleep(1500);      // the service throttles bursts
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        String found = "";
        try {
            paceDb();
            HttpURLConnection c = (HttpURLConnection) new URL("https://www.thesportsdb.com/api/v1/json/123/searchteams.php?t="
                    + java.net.URLEncoder.encode(ALIAS_MAP.containsKey(key) ? ALIAS_MAP.get(key) : club.replace("-", " "), "UTF-8")).openConnection();
            c.setConnectTimeout(5000);
            c.setReadTimeout(10000);
            try {
                dbAnswered(c.getResponseCode());
                if (c.getResponseCode() != 200) {
                    crestsPausedUntil = System.currentTimeMillis() + 10 * 60_000L;      // throttled: all the lookups wait
                    AppLog.w("crest search " + club + ": HTTP " + c.getResponseCode());
                    return "";
                }
                StringBuilder sb = new StringBuilder();
                try (java.io.BufferedReader r = new java.io.BufferedReader(new InputStreamReader(c.getInputStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = r.readLine()) != null) sb.append(line);
                }
                JSONArray teams = new JSONObject(sb.toString()).optJSONArray("teams");
                Set<String> words = tokens(club);
                for (int i = 0; teams != null && i < teams.length() && found.isEmpty(); i++) {
                    JSONObject t = teams.getJSONObject(i);
                    String badge = t.optString("strBadge", "");
                    if (!"Soccer".equals(t.optString("strSport")) || !badge.startsWith("https://")) continue;
                    if (similarity(words, tokens(t.optString("strTeam"))) >= 1.0) found = badge + "/small";
                }
            } finally {
                c.disconnect();
            }
        } catch (IOException | org.json.JSONException e) {
            crestsPausedUntil = System.currentTimeMillis() + 10 * 60_000L;      // unreachable: all the lookups wait
            AppLog.w("crest search " + club + ": " + e);
            return "";
        }
        searchFailedAt.remove(key);
        searchedCrests.put(key, found);
        try {
            if (!found.isEmpty()) Prefs.setFoundCrest(key, found);
            else Prefs.setCrestMiss(missKey(club), System.currentTimeMillis());
        } catch (RuntimeException ignored) {
        }
        return found;
    }

    /** Puts ESPN's score, minute, scorers and crests on each game it matches: same kickoff (±40 min) and team names. */
    private void applyScores(List<Game> list) {
        Ev[] events = pool;
        if (events.length == 0) return;
        Set<Ev> used = new HashSet<>();
        for (Game g : list) {
            if (g.homeWords == null) {
                g.homeWords = tokens(g.home);
                g.awayWords = tokens(g.away);
            }
            // The first event within the window (they are sorted by start).
            int lo = 0, hi = events.length;
            while (lo < hi) {
                int mid = (lo + hi) >>> 1;
                if (events[mid].start < g.start - 40 * 60_000L) lo = mid + 1; else hi = mid;
            }
            Ev best = null;
            double bestScore = 0;
            long bestGap = Long.MAX_VALUE;
            for (int i = lo; i < events.length && events[i].start <= g.start + 40 * 60_000L; i++) {
                Ev e = events[i];
                double s = similarity(g.homeWords, e.homeWords) + similarity(g.awayWords, e.awayWords);
                long gap = Math.abs(e.start - g.start);
                if (s > bestScore || (s == bestScore && gap < bestGap)) {
                    best = e;
                    bestScore = s;
                    bestGap = gap;
                }
            }
            // Both teams alike, or one team and the same minute: a lone shared word ("Sporting") isn't a match.
            if (best == null || !(bestScore >= 1.5 || (bestScore >= 1.0 && bestGap <= 5 * 60_000L))) {
                if (g.homeLogo.isEmpty()) g.homeLogo = portugueseCrest(g.competition, g.homeWords);
                if (g.awayLogo.isEmpty()) g.awayLogo = portugueseCrest(g.competition, g.awayWords);
                continue;
            }
            used.add(best);
            fill(g, best);
        }
        // The league games futnatv.net doesn't list (nothing there matched them): added, without a channel.
        long oldest = System.currentTimeMillis() - 8 * 24 * 3_600_000L;
        SimpleDateFormat day = new SimpleDateFormat("yyyy-MM-dd", Locale.US), clock = new SimpleDateFormat("HH'h'mm", Locale.US);
        day.setTimeZone(BRASILIA);
        clock.setTimeZone(BRASILIA);
        for (Ev e : events) {
            if (e.league.isEmpty() || used.contains(e) || e.start < oldest) continue;
            // The same two teams on futnatv.net at another hour (Alavés x Espanyol: 16h there, 17h on ESPN), up to a day
            // apart, are this game, never a second one: it takes ESPN's date and time
            Game twin = null;
            for (Game o : list) {
                if (o.scored || o.homeWords == null || Math.abs(o.start - e.start) > 24 * 3_600_000L) continue;
                if (similarity(o.homeWords, e.homeWords) + similarity(o.awayWords, e.awayWords) >= 1.5) {
                    twin = o;
                    break;
                }
            }
            if (twin != null) {
                twin.start = e.start;
                twin.date = day.format(e.start);
                twin.time = clock.format(e.start);
                fill(twin, e);
                continue;
            }
            Game g = new Game();
            g.date = day.format(e.start);
            g.time = clock.format(e.start);
            g.competition = e.league;
            g.home = shown(e.league, e.homeName);
            g.away = shown(e.league, e.awayName);
            g.start = e.start;
            g.homeWords = e.homeWords;
            g.awayWords = e.awayWords;
            if (!e.group.isEmpty() && nationsLeague(e.league)) {
                g.round = groupName(e.group);
                java.util.regex.Matcher division = java.util.regex.Pattern.compile("^Group ([A-D])\\d$").matcher(e.group);
                if (e.league.equals("UEFA Nations League") && division.find()) g.competition = e.league + " - " + division.group(1);
            }
            fill(g, e);
            g.broadcast = fixBroadcast(g.date, g.home, g.away, g.broadcast);
            list.add(g);
        }
        // A league game ESPN alone has comes without its round: the one most of its neighbors (same league, within 3 days)
        // have, when it is clearly the most (a rescheduled game nearby, Barcelona's 23rd round in December, doesn't count)
        java.util.regex.Pattern numbered = java.util.regex.Pattern.compile("^\\d+ª Rodada$");
        for (Game g : list) {
            if (!g.round.isEmpty() || hasBracket(g.competition) || nationsLeague(g.competition)) continue;
            Map<String, Integer> votes = new HashMap<>();
            for (Game o : list) {
                if (o == g || !o.competition.equals(g.competition) || Math.abs(o.start - g.start) > 3 * 24 * 3_600_000L
                        || !numbered.matcher(o.round).matches()) continue;
                Integer n = votes.get(o.round);
                votes.put(o.round, n == null ? 1 : n + 1);
            }
            String best = "";
            int first = 0, second = 0;
            for (Map.Entry<String, Integer> v : votes.entrySet()) {
                if (v.getValue() > first) {
                    second = first;
                    first = v.getValue();
                    best = v.getKey();
                } else if (v.getValue() > second) {
                    second = v.getValue();
                }
            }
            if (first >= 2 * second && first > 0) g.round = best;
        }
        // A game futnatv.net lists twice (an old date nobody corrected): the copy ESPN doesn't know goes, the one it has stays.
        // One still to come goes only when the copy that stays is futnatv's too (Cruz Azul x Toluca on 5/12 and 6/12), so
        // its channels aren't lost to an ESPN-only copy.
        long now = System.currentTimeMillis();
        for (Iterator<Game> it = list.iterator(); it.hasNext(); ) {
            Game g = it.next();
            if (g.scored || g.homeWords == null) continue;
            boolean ahead = g.start > now;
            for (Game o : list) {
                if (o == g || !o.scored || o.homeWords == null || Math.abs(o.start - g.start) > 72 * 3_600_000L) continue;
                if (ahead && o.broadcast.isEmpty()) continue;
                if (similarity(g.homeWords, o.homeWords) + similarity(g.awayWords, o.awayWords) >= 1.5) {
                    it.remove();
                    break;
                }
            }
        }
        // Clubs no list has (small cups, lower divisions): looked up one by one, a few per refresh
        for (Game g : list) {
            if (nationsLeague(g.competition)) continue;       // the national teams' crests come from ESPN's team lists
            if (g.homeLogo.isEmpty()) {
                g.homeLogo = cachedCrest(g.home);
                if (g.homeLogo.isEmpty()) queueCrest(g.home);
            }
            if (g.awayLogo.isEmpty()) {
                g.awayLogo = cachedCrest(g.away);
                if (g.awayLogo.isEmpty()) queueCrest(g.away);
            }
        }
    }

    /** Puts one ESPN event's status, score, scorers and crests on a game. */
    private static void fill(Game g, Ev best) {
        // futnatv.net's loose "Amistoso" or "Eliminatórias" takes our fuller name, so the games sit (and have a table) under one
        if (g.competition.equals("Amistoso") && best.league.equals(FRIENDLY)) g.competition = best.league;
        else if (g.competition.startsWith("Eliminat") && best.league.startsWith("Eliminat")) g.competition = best.league;
        g.scored = true;
        g.homeId = best.homeId;
        g.awayId = best.awayId;
        g.homeLogo = best.homeLogo.isEmpty() ? portugueseCrest(g.competition, g.homeWords) : best.homeLogo;
        g.awayLogo = best.awayLogo.isEmpty() ? portugueseCrest(g.competition, g.awayWords) : best.awayLogo;
        g.status = best.state;
        g.minute = best.minute;
        boolean played = best.state != UPCOMING && best.state != POSTPONED;
        g.homeGoals = played ? best.homeScore : -1;
        g.awayGoals = played ? best.awayScore : -1;
        g.goals = best.goals;
    }

    /** Joins the days and puts each game's status (from ESPN where it matches, else guessed from the clock). */
    private void rebuild() {
        List<Game> list = new ArrayList<>();
        String oldest = dateKey(System.currentTimeMillis() - 8 * 24 * 3_600_000L);
        synchronized (byDate) {
            byDate.keySet().removeIf(k -> k.compareTo(oldest) < 0);   // days that have left the week
            for (List<Game> day : byDate.values()) for (Game g : day) list.add(g.copy());
        }
        list.removeIf(g -> EXCLUDED.contains(g.competition) || womenOrYouth(g.competition) || womenOrYouth(g.home) || womenOrYouth(g.away)
                || g.home.endsWith(" F") || g.away.endsWith(" F"));
        long now = System.currentTimeMillis();
        for (Game g : list) {
            // futnatv.net's plain "Amistoso" with a main national team ("Brasil x Japão") is a national teams' friendly
            if (g.competition.equals("Amistoso") && (mainNation(g.home) || mainNation(g.away))) g.competition = FRIENDLY;
            g.scored = false;
            g.goals = new ArrayList<>();
            g.homeGoals = g.awayGoals = -1;
            g.minute = "";
            g.status = now < g.start ? UPCOMING : now < g.start + GAME_MS ? LIVE : FINISHED;
        }
        applyScores(list);
        list.removeIf(g -> EXCLUDED.contains(g.competition));       // the games only ESPN has are named just now
        Collections.sort(list, new Comparator<Game>() {
            @Override public int compare(Game a, Game b) { return Long.compare(a.start, b.start); }
        });
        all = list;
        saveHistory(list);
    }

    /** Women's football and the youth categories ("sub-17", "Sub 20"): never listed. The World Cup is always wanted, women's included. */
    static boolean womenOrYouth(String competition) {
        String n = competition.toLowerCase(Locale.ROOT);
        boolean youth = n.matches(".*\\bsub[- ]?\\d+.*");
        if (n.contains("copa do mundo") && !youth) return false;      // the adult World Cup, men's or women's: never hidden
        return youth || n.contains("femin") || n.contains("women") || n.contains("nwsl") || n.matches(".*\\bfem\\b.*")
                || n.matches(".*\\bw\\b.*");
    }

    private static String id(Game g) {
        return g.date + "|" + g.time + "|" + g.home + "|" + g.away;
    }

    // MARK: - Flamengo's recent results (the schedule only looks back a day; the last games are kept on disk)

    private static final int HISTORY = 6;

    static boolean proGame(Game g) {
        String c = g.competition.toLowerCase(Locale.ROOT);
        return g.flamengo() && !c.contains("femin") && !c.contains("sub-") && !g.home.endsWith(" F") && !g.away.endsWith(" F");
    }

    private void saveHistory(List<Game> list) {
        try {
            Map<String, JSONObject> kept = new HashMap<>();
            JSONArray old = new JSONArray(store.getString("flaHistory", "[]"));
            for (int i = 0; i < old.length(); i++) {
                JSONObject o = old.getJSONObject(i);
                kept.put(o.getString("date") + "|" + o.getString("time") + "|" + o.getString("home") + "|" + o.getString("away"), o);
            }
            boolean changed = false;
            for (Game g : list) {
                if (!proGame(g) || g.status != FINISHED || !g.scored || g.homeGoals < 0) continue;
                String key = id(g);
                JSONObject o = kept.get(key);
                if (o != null && o.optInt("hg") == g.homeGoals && o.optInt("ag") == g.awayGoals) continue;
                o = new JSONObject();
                o.put("date", g.date).put("time", g.time).put("competition", g.competition).put("round", g.round)
                        .put("home", g.home).put("away", g.away).put("hg", g.homeGoals).put("ag", g.awayGoals)
                        .put("broadcast", g.broadcast).put("start", g.start).put("hl", g.homeLogo).put("al", g.awayLogo);
                kept.put(key, o);
                changed = true;
            }
            if (!changed) return;
            List<JSONObject> sorted = new ArrayList<>(kept.values());
            Collections.sort(sorted, new Comparator<JSONObject>() {
                @Override public int compare(JSONObject a, JSONObject b) { return Long.compare(b.optLong("start"), a.optLong("start")); }
            });
            JSONArray out = new JSONArray();
            for (int i = 0; i < Math.min(HISTORY, sorted.size()); i++) out.put(sorted.get(i));
            store.edit().putString("flaHistory", out.toString()).apply();
        } catch (org.json.JSONException e) {
            AppLog.w("football history: " + e.getMessage());
        }
    }

    /** Flamengo's last finished games, oldest first, from earlier days too; the ones the schedule still lists are left out. */
    /** Flamengo's coming games from ESPN's team calendar (no channel known), soonest first. */
    List<Game> fixtures() {
        return fixtures;
    }

    private volatile List<Game> fixtures = new ArrayList<>();
    private volatile long fixturesAt, fixturesFailedAt;
    private static final String[][] FLA_LEAGUES = {{"bra.1", "Brasileirão - Série A"}, {"conmebol.libertadores", "Libertadores"},
            {"bra.copa_do_brazil", "Copa do Brasil"}, {"conmebol.recopa", "Recopa Sul-Americana"}};

    private void loadFixtures() {
        long now = System.currentTimeMillis();
        if (now - fixturesAt < 3 * 3_600_000L || now - fixturesFailedAt < 10 * 60_000L) return;
        List<Game> out = new ArrayList<>();
        SimpleDateFormat day = new SimpleDateFormat("yyyy-MM-dd", Locale.US), clock = new SimpleDateFormat("HH'h'mm", Locale.US);
        day.setTimeZone(BRASILIA);
        clock.setTimeZone(BRASILIA);
        SimpleDateFormat iso = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm'Z'", Locale.US);
        iso.setTimeZone(TimeZone.getTimeZone("UTC"));
        boolean any = false;
        for (String[] league : FLA_LEAGUES) {
            try {
                JSONArray events = new JSONObject(get("https://site.api.espn.com/apis/site/v2/sports/soccer/" + league[0]
                        + "/teams/819/schedule?fixture=true")).optJSONArray("events");
                any = true;
                for (int i = 0; events != null && i < events.length(); i++) {
                    JSONObject e = events.getJSONObject(i);
                    JSONObject comp = e.getJSONArray("competitions").getJSONObject(0);
                    if (!"pre".equals(comp.getJSONObject("status").getJSONObject("type").optString("state"))) continue;
                    Game g = new Game();
                    g.start = iso.parse(e.getString("date")).getTime();
                    g.date = day.format(g.start);
                    g.time = clock.format(g.start);
                    g.competition = league[1];
                    JSONArray teams = comp.getJSONArray("competitors");
                    for (int t = 0; t < teams.length(); t++) {
                        JSONObject team = teams.getJSONObject(t);
                        JSONObject info = team.getJSONObject("team");
                        JSONArray logos = info.optJSONArray("logos");
                        String logo = logos != null && logos.length() > 0 ? logos.getJSONObject(0).optString("href", "") : info.optString("logo", "");
                        if ("home".equals(team.optString("homeAway"))) {
                            g.home = info.optString("displayName");
                            g.homeLogo = logo;
                        } else {
                            g.away = info.optString("displayName");
                            g.awayLogo = logo;
                        }
                    }
                    if (g.home.isEmpty() || g.away.isEmpty()) continue;
                    out.add(g);
                }
            } catch (IOException | org.json.JSONException | java.text.ParseException | RuntimeException e) {
                AppLog.w("flamengo fixtures " + league[0] + ": " + e.getMessage());
            }
        }
        if (!any) {
            fixturesFailedAt = now;
            return;
        }
        Collections.sort(out, new Comparator<Game>() {
            @Override public int compare(Game a, Game b) { return Long.compare(a.start, b.start); }
        });
        fixtures = out;
        fixturesAt = now;
        try {      // kept, so the coming games are there from the start next time (they came in last, after the week's list)
            JSONArray a = new JSONArray();
            for (Game g : out) a.put(new JSONObject().put("date", g.date).put("time", g.time).put("competition", g.competition)
                    .put("home", g.home).put("away", g.away).put("start", g.start).put("hl", g.homeLogo).put("al", g.awayLogo));
            store.edit().putString("flaFixtures", a.toString()).apply();
        } catch (org.json.JSONException e) {
            AppLog.w("flamengo fixtures save: " + e.getMessage());
        }
    }

    /** The coming games kept from the last fetch, the ones not played yet. */
    private List<Game> savedFixtures() {
        List<Game> out = new ArrayList<>();
        try {
            JSONArray a = new JSONArray(store.getString("flaFixtures", "[]"));
            long now = System.currentTimeMillis();
            for (int i = 0; i < a.length(); i++) {
                JSONObject o = a.getJSONObject(i);
                Game g = new Game();
                g.date = o.getString("date");
                g.time = o.getString("time");
                g.competition = o.optString("competition");
                g.home = o.getString("home");
                g.away = o.getString("away");
                g.start = o.optLong("start");
                g.homeLogo = o.optString("hl");
                g.awayLogo = o.optString("al");
                if (g.start > now) out.add(g);
            }
        } catch (org.json.JSONException e) {
            AppLog.w("flamengo fixtures read: " + e.getMessage());
        }
        return out;
    }

    // MARK: - Flamengo's seasons (ESPN's team schedule, one year at a time; a year is kept on disk once it is over)

    static final int FIRST_SEASON = 2008;
    private static final long SEASON_EVERY = 6 * 3_600_000L;
    private static final String[][] FLA_SEASON_LEAGUES = {{"bra.1", "Brasileirão - Série A"}, {"conmebol.libertadores", "Libertadores"},
            {"bra.copa_do_brazil", "Copa do Brasil"}, {"conmebol.sudamericana", "Sul-Americana"}, {"conmebol.recopa", "Recopa Sul-Americana"},
            {"fifa.cwc", "Mundial de Clubes"}, {"bra.camp.carioca", "Campeonato Carioca"}};
    private static final ExecutorService SEASONER = Executors.newSingleThreadExecutor();
    private final Map<Integer, List<Game>> seasons = new HashMap<>();
    private final Set<Integer> seasonBusy = new HashSet<>();
    private SharedPreferences seasonStore;

    private synchronized SharedPreferences seasonStore() {
        if (seasonStore == null) seasonStore = context.getSharedPreferences("flaseasons", Context.MODE_PRIVATE);
        return seasonStore;
    }

    static int thisSeason() {
        return Calendar.getInstance(BRASILIA).get(Calendar.YEAR);
    }

    /** The year's finished games, latest first, when they are on hand (in memory or on disk); null before the year is loaded. */
    List<Game> season(int year) {
        synchronized (seasons) {
            List<Game> got = seasons.get(year);
            if (got != null) return got;
        }
        String raw = seasonStore().getString("d" + year, null);
        if (raw == null) return null;
        List<Game> out = new ArrayList<>();
        try {
            JSONArray a = new JSONObject(raw).getJSONArray("games");
            for (int i = 0; i < a.length(); i++) {
                JSONObject o = a.getJSONObject(i);
                Game g = new Game();
                g.date = o.getString("date");
                g.time = o.getString("time");
                g.competition = o.getString("competition");
                g.home = o.getString("home");
                g.away = o.getString("away");
                g.homeGoals = o.getInt("hg");
                g.awayGoals = o.getInt("ag");
                g.start = o.getLong("start");
                g.homeLogo = o.optString("hl");
                g.awayLogo = o.optString("al");
                g.status = FINISHED;
                g.scored = true;
                out.add(g);
            }
        } catch (org.json.JSONException e) {
            AppLog.w("season " + year + ": " + e.getMessage());
            return null;
        }
        synchronized (seasons) {
            seasons.put(year, out);
        }
        return out;
    }

    /** Whether the year has to be fetched (never loaded; or this year's, at least {@link #SEASON_EVERY} old) and isn't being now. */
    boolean seasonNeeded(int year) {
        synchronized (seasons) {
            if (seasonBusy.contains(year)) return false;
        }
        String raw = seasonStore().getString("d" + year, null);
        if (raw == null) return true;
        if (year < thisSeason()) return false;
        try {
            return System.currentTimeMillis() - new JSONObject(raw).optLong("at") > SEASON_EVERY;
        } catch (org.json.JSONException e) {
            return true;
        }
    }

    boolean seasonBusy(int year) {
        synchronized (seasons) {
            return seasonBusy.contains(year);
        }
    }

    /** Fetches the year in the background (every championship, one after the other) and calls back on the main thread; `ok` is false when none answered. */
    void loadSeason(final int year, final Runnable done) {
        synchronized (seasons) {
            if (!seasonBusy.add(year)) return;
        }
        SEASONER.execute(new Runnable() {
            @Override public void run() {
                boolean ok = false, failed = false;
                List<JSONObject> rows = new ArrayList<>();
                SimpleDateFormat day = new SimpleDateFormat("yyyy-MM-dd", Locale.US), clock = new SimpleDateFormat("HH'h'mm", Locale.US);
                day.setTimeZone(BRASILIA);
                clock.setTimeZone(BRASILIA);
                SimpleDateFormat iso = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm'Z'", Locale.US);
                iso.setTimeZone(TimeZone.getTimeZone("UTC"));
                Set<String> taken = new HashSet<>();
                for (String[] league : FLA_SEASON_LEAGUES) {
                    // ESPN files a game under its season, not its date (the Mundial of February 2023 is in "2022"): a year is the games
                    // dated in it, from the season of that year and, for the championships that cross the new year, the one before.
                    boolean crosses = !league[0].equals("bra.1") && !league[0].equals("bra.copa_do_brazil");
                    int[] seasonsToAsk = crosses || year == 2021 ? new int[] {year, year - 1} : new int[] {year};
                    for (int season : seasonsToAsk) {
                    try {
                        JSONArray events = new JSONObject(get("https://site.api.espn.com/apis/site/v2/sports/soccer/" + league[0]
                                + "/teams/819/schedule?season=" + season)).optJSONArray("events");
                        ok = true;
                        for (int i = 0; events != null && i < events.length(); i++) {
                            JSONObject comp = events.getJSONObject(i).getJSONArray("competitions").getJSONObject(0);
                            if (!comp.getJSONObject("status").getJSONObject("type").optBoolean("completed")) continue;
                            JSONObject row = new JSONObject();
                            long start = iso.parse(events.getJSONObject(i).getString("date")).getTime();
                            if (!day.format(start).startsWith(year + "-") || !taken.add(league[0] + "|" + start)) continue;
                            row.put("date", day.format(start)).put("time", clock.format(start)).put("start", start).put("competition", league[1]);
                            JSONArray teams = comp.getJSONArray("competitors");
                            for (int t = 0; t < teams.length(); t++) {
                                JSONObject team = teams.getJSONObject(t), info = team.getJSONObject("team");
                                JSONArray logos = info.optJSONArray("logos");
                                String logo = logos != null && logos.length() > 0 ? logos.getJSONObject(0).optString("href", "") : info.optString("logo", "");
                                String side = "home".equals(team.optString("homeAway")) ? "h" : "a";
                                Object score = team.opt("score");
                                int goals = score instanceof JSONObject ? (int) ((JSONObject) score).optDouble("value", -1)
                                        : score != null ? (int) Double.parseDouble(String.valueOf(score)) : -1;
                                row.put(side.equals("h") ? "home" : "away", info.optString("displayName")).put(side + "g", goals).put(side + "l", logo);
                            }
                            if (row.has("home") && row.has("away") && row.optInt("hg", -1) >= 0 && row.optInt("ag", -1) >= 0) rows.add(row);
                        }
                    } catch (IOException | org.json.JSONException | java.text.ParseException | RuntimeException e) {
                        AppLog.w("season " + year + " " + league[0] + ": " + e.getMessage());
                        failed = true;      // a year missing a championship isn't kept: it would stay that way
                    }
                    }
                }
                if (ok && !failed) {
                    Collections.sort(rows, new Comparator<JSONObject>() {
                        @Override public int compare(JSONObject a, JSONObject b) { return Long.compare(b.optLong("start"), a.optLong("start")); }
                    });
                    try {
                        JSONArray a = new JSONArray();
                        for (JSONObject r : rows) a.put(r);
                        seasonStore().edit().putString("d" + year, new JSONObject().put("at", System.currentTimeMillis()).put("games", a).toString()).apply();
                        synchronized (seasons) {
                            seasons.remove(year);     // read again from disk, in the same shape as the next run's
                        }
                    } catch (org.json.JSONException e) {
                        AppLog.w("season " + year + ": " + e.getMessage());
                    }
                }
                synchronized (seasons) {
                    seasonBusy.remove(year);
                }
                main.post(done);
            }
        });
    }

    List<Game> history() {
        List<Game> out = new ArrayList<>();
        // A kept result gives way to the listed copy only once that one has its score: right after the start the week's
        // list has the game without it (Palmeiras 1 x 1 showed as "x" until the scores came)
        Set<String> listed = new HashSet<>();
        for (Game g : all) if (g.homeGoals >= 0 && g.awayGoals >= 0) listed.add(id(g));
        try {
            JSONArray a = new JSONArray(store.getString("flaHistory", "[]"));
            for (int i = 0; i < a.length(); i++) {
                JSONObject o = a.getJSONObject(i);
                Game g = new Game();
                g.date = o.getString("date");
                g.time = o.getString("time");
                g.competition = o.optString("competition");
                g.round = o.optString("round");
                g.home = o.getString("home");
                g.away = o.getString("away");
                g.homeGoals = o.optInt("hg", -1);
                g.awayGoals = o.optInt("ag", -1);
                g.broadcast = cleanBroadcast(o.optString("broadcast"));
                g.start = o.optLong("start");
                g.homeLogo = o.optString("hl");
                g.awayLogo = o.optString("al");
                g.status = FINISHED;
                g.scored = true;
                if (!listed.contains(id(g))) out.add(g);
            }
        } catch (org.json.JSONException e) {
            AppLog.w("football history: " + e.getMessage());
        }
        Collections.reverse(out);
        return out;
    }

    // MARK: - Names: futnatv's against ESPN's

    private static final Set<String> STOP = new HashSet<>(Arrays.asList("fc", "cf", "sc", "ac", "afc", "club", "de", "da", "do", "del", "the",
            "fk", "sk", "cd", "cp", "as", "ss", "us", "ssc", "rc", "rcd", "ud", "sd", "ca", "cs", "bk", "if", "ik", "sv", "vfb", "vfl", "tsv", "fsv"));

    /** futnatv's short or Portuguese names (as normalized words) → ESPN's. */
    private static final String[][] ALIASES = {
        {"ne revolution", "New England Revolution"}, {"ny red bulls", "Red Bull New York"}, {"v whitecaps", "Vancouver Whitecaps"},
        {"slavia praga", "Slavia Prague"}, {"athletico pr", "Athletico Paranaense"}, {"bayern de munique", "Bayern Munich"},
        {"hamburgo", "Hamburg"}, {"internazionale", "Inter Milan"}, {"psg", "Paris Saint-Germain"}, {"pumas", "UNAM"},
        {"sporting kc", "Sporting Kansas City"}, {"tigres", "Tigres UANL"}, {"betis", "Real Betis"}, {"spartak", "Spartak Moscow"},
        {"man city", "Manchester City"}, {"man united", "Manchester United"}, {"spurs", "Tottenham Hotspur"},
        {"wolves", "Wolverhampton Wanderers"}, {"atletico de madrid", "Atletico Madrid"}, {"la galaxy", "LA Galaxy"},
        {"olympique de marseille", "Marseille"}, {"olympique marseille", "Marseille"}, {"olympique lyonnais", "Lyon"},
        {"sparta praha", "Sparta Prague"}, {"bohemians", "Bohemians 1905"}, {"dep maldonado", "Deportivo Maldonado"},
        {"liverpool uru", "Liverpool Montevideo"}, {"juventud uru", "Juventud"}, {"shamal", "Al Shamal"},
        {"auxerre", "AJ Auxerre"}, {"rennes", "Stade Rennais"}, {"le havre", "Le Havre AC"},
        {"al taawon", "Al Taawoun"}, {"copenhagen", "F.C. Kobenhavn"}, {"iberia tbilisi", "Iberia 1999"},
        {"brondby", "Brondby IF"}, {"sonderjyske", "Sonderjyske Fodbold"}, {"america mex", "America"},
        {"salamanca", "Salamanca UDS"}, {"jaen", "Real Jaen"}, {"sj earthquakes", "San Jose Earthquakes"},
        // national teams: futnatv's Portuguese names against ESPN's English ones
        {"azerbaijao", "Azerbaijan"}, {"bielorrussia", "Belarus"}, {"belgica", "Belgium"},
        {"bosnia e herzegovina", "Bosnia-Herzegovina"}, {"croacia", "Croatia"}, {"chipre", "Cyprus"},
        {"republica tcheca", "Czechia"}, {"tchequia", "Czechia"}, {"dinamarca", "Denmark"}, {"inglaterra", "England"},
        {"estonia", "Estonia"}, {"ilhas faroe", "Faroe Islands"}, {"finlandia", "Finland"}, {"franca", "France"},
        {"alemanha", "Germany"}, {"grecia", "Greece"}, {"hungria", "Hungary"}, {"islandia", "Iceland"},
        {"italia", "Italy"}, {"cazaquistao", "Kazakhstan"}, {"letonia", "Latvia"}, {"lituania", "Lithuania"},
        {"luxemburgo", "Luxembourg"}, {"moldavia", "Moldova"}, {"paises baixos", "Netherlands"},
        {"macedonia do norte", "North Macedonia"}, {"irlanda do norte", "Northern Ireland"}, {"noruega", "Norway"},
        {"polonia", "Poland"}, {"irlanda", "Republic of Ireland"}, {"romenia", "Romania"}, {"escocia", "Scotland"},
        {"servia", "Serbia"}, {"eslovaquia", "Slovakia"}, {"eslovenia", "Slovenia"}, {"espanha", "Spain"},
        {"suecia", "Sweden"}, {"suica", "Switzerland"}, {"turquia", "Turkiye"}, {"ucrania", "Ukraine"},
        {"pais de gales", "Wales"}, {"gales", "Wales"}, {"armenia", "Armenia"}, {"albania", "Albania"},
    };
    /** The national teams: the name in Portuguese (as futnatv.net writes it) and ESPN's English one. */
    private static final String[][] NATIONS = {
        {"Brasil", "Brazil"}, {"Argentina", "Argentina"}, {"França", "France"}, {"Inglaterra", "England"}, {"Espanha", "Spain"},
        {"Alemanha", "Germany"}, {"Portugal", "Portugal"}, {"Itália", "Italy"}, {"Países Baixos", "Netherlands"}, {"Holanda", "Netherlands"},
        {"Bélgica", "Belgium"}, {"Croácia", "Croatia"}, {"Uruguai", "Uruguay"}, {"Colômbia", "Colombia"}, {"México", "Mexico"},
        {"Estados Unidos", "United States"}, {"EUA", "United States"}, {"Japão", "Japan"}, {"Coreia do Sul", "South Korea"}, {"Marrocos", "Morocco"},
        {"Senegal", "Senegal"}, {"Suíça", "Switzerland"}, {"Dinamarca", "Denmark"}, {"Chile", "Chile"}, {"Equador", "Ecuador"},
        {"Paraguai", "Paraguay"}, {"Peru", "Peru"}, {"Canadá", "Canada"}, {"Austrália", "Australia"}, {"Nigéria", "Nigeria"},
        {"Egito", "Egypt"}, {"Suécia", "Sweden"}, {"Noruega", "Norway"}, {"Áustria", "Austria"}, {"Polônia", "Poland"},
        {"Ucrânia", "Ukraine"}, {"Turquia", "Türkiye"}, {"Sérvia", "Serbia"}, {"Escócia", "Scotland"}, {"País de Gales", "Wales"},
        {"República Tcheca", "Czechia"}, {"Tchéquia", "Czechia"}, {"Venezuela", "Venezuela"}, {"Argélia", "Algeria"},
        {"Costa do Marfim", "Ivory Coast"}, {"Camarões", "Cameroon"}, {"Irã", "Iran"}, {"Arábia Saudita", "Saudi Arabia"},
        {"Gana", "Ghana"}, {"Tunísia", "Tunisia"}, {"Costa Rica", "Costa Rica"}, {"Bolívia", "Bolivia"}, {"África do Sul", "South Africa"},
        {"Mali", "Mali"}, {"Panamá", "Panama"}, {"Jamaica", "Jamaica"}, {"Albânia", "Albania"}, {"Armênia", "Armenia"},
        {"Azerbaijão", "Azerbaijan"}, {"Belarus", "Belarus"}, {"Bielorrússia", "Belarus"}, {"Bósnia e Herzegovina", "Bosnia-Herzegovina"},
        {"Bulgária", "Bulgaria"}, {"Chipre", "Cyprus"}, {"Estônia", "Estonia"}, {"Ilhas Faroé", "Faroe Islands"}, {"Finlândia", "Finland"},
        {"Geórgia", "Georgia"}, {"Grécia", "Greece"}, {"Hungria", "Hungary"}, {"Islândia", "Iceland"}, {"Israel", "Israel"},
        {"Cazaquistão", "Kazakhstan"}, {"Kosovo", "Kosovo"}, {"Letônia", "Latvia"}, {"Liechtenstein", "Liechtenstein"}, {"Lituânia", "Lithuania"},
        {"Luxemburgo", "Luxembourg"}, {"Malta", "Malta"}, {"Moldávia", "Moldova"}, {"Montenegro", "Montenegro"}, {"Macedônia do Norte", "North Macedonia"},
        {"Irlanda do Norte", "Northern Ireland"}, {"Irlanda", "Republic of Ireland"}, {"Romênia", "Romania"}, {"San Marino", "San Marino"},
        {"Eslováquia", "Slovakia"}, {"Eslovênia", "Slovenia"}, {"Andorra", "Andorra"}, {"Gibraltar", "Gibraltar"},
        {"Trinidad e Tobago", "Trinidad and Tobago"}, {"Antigua e Barbuda", "Antigua and Barbuda"}, {"Ilhas Caymã", "Cayman Islands"},
        {"Guiana", "Guyana"}, {"Martinica", "Martinique"}, {"Guadalupe", "Guadeloupe"}, {"Cuba", "Cuba"}, {"Curaçao", "Curacao"},
        {"Haiti", "Haiti"}, {"Honduras", "Honduras"}, {"Guatemala", "Guatemala"}, {"El Salvador", "El Salvador"}, {"Suriname", "Suriname"},
        {"Barbados", "Barbados"}, {"Aruba", "Aruba"}, {"Bonaire", "Bonaire"}, {"Nicarágua", "Nicaragua"}, {"Belize", "Belize"},
        {"Cabo Verde", "Cape Verde"}, {"RD Congo", "DR Congo"}, {"Burkina Faso", "Burkina Faso"}, {"Angola", "Angola"}, {"Catar", "Qatar"},
        {"Iraque", "Iraq"}, {"Uzbequistão", "Uzbekistan"}, {"Jordânia", "Jordan"}, {"China", "China"}, {"Índia", "India"},
        {"Nova Zelândia", "New Zealand"}, {"Emirados Árabes Unidos", "United Arab Emirates"}, {"Omã", "Oman"},
        {"Rússia", "Russia"}, {"Singapura", "Singapore"}, {"Síria", "Syria"}, {"Kuwait", "Kuwait"}, {"Líbano", "Lebanon"},
        {"Indonésia", "Indonesia"}, {"Palestina", "Palestine"}, {"Bahrein", "Bahrain"}, {"Iêmen", "Yemen"}, {"Malásia", "Malaysia"},
        {"Vietnã", "Vietnam"}, {"Taipé Chinês", "Chinese Taipei"}, {"Quirguistão", "Kyrgyz Republic"}, {"Essuatíni", "Eswatini"},
        {"Tailândia", "Thailand"}, {"Filipinas", "Philippines"}, {"Coreia do Norte", "North Korea"},
    };
    private static final Map<String, String> ALIAS_MAP = new HashMap<>();
    private static final Map<String, String> PT_NAME = new HashMap<>();     // ESPN's English national team name -> Portuguese
    static {
        for (String[] a : ALIASES) ALIAS_MAP.put(a[0], a[1]);
        for (String[] n : NATIONS) {
            ALIAS_MAP.put(normalize(n[0]), n[1]);
            if (!PT_NAME.containsKey(n[1])) PT_NAME.put(n[1], n[0]);       // the first Portuguese name listed is the one shown
        }
    }

    /** A team's name as shown: a national team of ESPN's list in Portuguese, any other name as it came. */
    private static String shown(String league, String name) {
        if (!nationsLeague(league)) return name;
        String pt = PT_NAME.get(name);
        return pt != null ? pt : name;
    }

    private static String normalize(String name) {
        String s = Normalizer.normalize(name, Normalizer.Form.NFD).replaceAll("\\p{M}", "").toLowerCase(Locale.ROOT)
                .replace("ø", "o").replace("æ", "ae").replace("œ", "oe").replace("ł", "l").replace("đ", "d").replace("ß", "ss");
        return s.replaceAll("[^a-z0-9]+", " ").trim();
    }

    private static Set<String> tokens(String name) {
        String s = normalize(name);
        String alias = ALIAS_MAP.get(s);
        if (alias != null) s = normalize(alias);
        Set<String> out = new HashSet<>();
        for (String t : s.split(" ")) if (!t.isEmpty() && !STOP.contains(t)) out.add(t);
        return out;
    }

    /** 0 to 1: how much of the shorter name's words the other has (1 = same words, or one contains the other). */
    private static double similarity(Set<String> x, Set<String> y) {
        if (x.isEmpty() || y.isEmpty()) return 0;
        int common = 0;
        for (String t : x) if (y.contains(t)) common++;
        if (common == 0) {      // "Man City" and "Manchester City": a word that starts with the other's
            for (String t : x) for (String u : y) if (t.length() >= 4 && u.length() >= 4 && (t.startsWith(u) || u.startsWith(t))) common++;
        }
        return Math.min(1.0, (double) common / Math.min(x.size(), y.size()));
    }

    // MARK: - Channels

    private static final String[] GLOBOPLAY = {"com.globo.globotv"};
    private static final String[] DISNEY = {"com.disney.disneyplus", "com.espn.score_center"};

    /**
     * The broadcasters in "SporTV e Premiere", "YouTube (GOAT) e Disney+"..., best first for a click: free-to-air TV
     * (Globo, Record, SBT, Band...), then YouTube, then the pay channels that Claro TV carries (SporTV, ESPN,
     * Premiere...), then the streaming apps.
     */
    static List<Channel> channels(Game g) {
        List<Channel> out = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (String raw : splitChannels(g.broadcast)) {
            String name = raw.trim();
            if (name.isEmpty()) continue;
            String n = name.toLowerCase(Locale.ROOT);
            Channel c;
            if (n.contains("youtube") || n.contains("goat") || n.contains("cazé") || n.contains("caze")) {
                c = new Channel(name, Channel.YOUTUBE, new String[] {"com.google.android.youtube.tv", "com.google.android.youtube.tvunplugged"},
                        g.youtubeUrl.isEmpty() ? null : g.youtubeUrl);
                // futnatv.net's video is sometimes the wrong one (private): then the game live on that channel, by a search
                String who = name.contains("(") && name.contains(")") ? name.substring(name.indexOf('(') + 1, name.lastIndexOf(')')) : "";
                c.fallback = "https://www.youtube.com/results?search_query=" + android.net.Uri.encode(g.home + " x " + g.away + " ao vivo"
                        + (who.isEmpty() ? "" : " " + who));
                c.home = g.home;
                c.away = g.away;
            } else if (n.contains("globoplay")) {
                c = new Channel(name, Channel.STREAMING, GLOBOPLAY, null);
            } else if (n.equals("globo") || n.equals("tv globo") || n.startsWith("globo ") || n.contains("record") || n.equals("sbt")
                    || n.equals("band") || n.contains("redetv") || n.contains("tv brasil") || n.equals("cultura") || n.contains("gazeta")) {
                c = new Channel(name, Channel.OPEN_TV, new String[0], null);
            } else if (n.contains("sportv") || n.contains("combate")) {
                c = new Channel(name, Channel.CLARO, GLOBOPLAY, null);
            } else if (n.contains("premiere")) {
                c = new Channel(name, Channel.CLARO, new String[] {"br.com.globosat.premiere", "com.globo.premiere", "com.globo.globotv"}, null);
            } else if (n.contains("espn")) {
                c = new Channel(name, Channel.CLARO, DISNEY, null);
            } else if (n.contains("tnt")) {
                c = new Channel(name, Channel.CLARO, new String[] {"com.wbd.stream", "com.hbo.hbonow"}, null);
            } else if (n.contains("bandsports") || n.contains("band sports") || n.contains("fox sports")
                    || n.contains("sportynet") || n.contains("xsports") || n.contains("x sports")) {
                c = new Channel(name, Channel.CLARO, new String[0], null);
            } else if (n.contains("disney") || n.contains("star+")) {
                c = new Channel(name, Channel.STREAMING, DISNEY, null);
            } else if (n.contains("prime")) {
                c = new Channel(name, Channel.STREAMING, new String[] {"com.amazon.amazonvideo.livingroom", "com.amazon.firebat", "com.amazon.avod"},
                        primeSearch(g));
            } else if (n.contains("max")) {
                c = new Channel(name, Channel.STREAMING, new String[] {"com.wbd.stream", "com.hbo.hbonow"}, null);
            } else if (n.contains("paramount")) {
                c = new Channel(name, Channel.STREAMING, new String[] {"com.cbs.ott", "com.cbs.ca"}, null);
            } else if (n.contains("dazn")) {
                c = new Channel(name, Channel.STREAMING, new String[] {"com.dazn"}, null);
            } else if (n.contains("netflix")) {
                c = new Channel(name, Channel.STREAMING, new String[] {"com.netflix.ninja"}, null);
            } else if (n.contains("apple")) {
                c = new Channel(name, Channel.STREAMING, new String[] {"com.apple.atve.androidtv.appletv", "com.apple.atve.sony.appletv"}, null);
            } else {
                c = new Channel(name, Channel.OTHER, new String[0], null);     // a TV channel or site with no way to open it here
            }
            if (c.kind == Channel.OPEN_TV) applyRegion(c);
            if (c.home.isEmpty()) {      // the clubs, for Claro tv+ to find which Premiere shows the game
                c.home = g.home;
                c.away = g.away;
            }
            if (seen.add(c.name.toLowerCase(Locale.ROOT))) out.add(c);
        }
        Collections.sort(out, new Comparator<Channel>() {
            @Override public int compare(Channel a, Channel b) { return Integer.compare(a.kind, b.kind); }
        });
        return out;
    }

    /**
     * Prime Video has no address for one game here, but its search opens with both clubs typed in and the live game as
     * the first card, which beats its home screen.
     */
    private static String primeSearch(Game g) {
        return "https://app.primevideo.com/search?phrase=" + android.net.Uri.encode(g.home + " " + g.away);
    }

    /** The channels as the lists show them: "YT" for YouTube, and Globo without the states it airs in (those show on click). */
    static String shortBroadcast(String text) {
        return text.replaceAll("(?i)\\byoutube\\b", "YT").replaceAll("(Globo)\\s*\\([^)]*\\)", "$1");
    }

    /**
     * futnatv.net sometimes lists a channel it has no name for as "<>" (escaped, in its data): left out, with the " e " or
     * comma that joined it ("<> e Disney+" is "Disney+").
     */
    static String cleanBroadcast(String text) {
        String s = text.replace("\\u003c>", "").replace("\\u003c", "<").replace("<>", "");
        s = s.replaceAll("\\s+e\\s+e\\s+", " e ").replaceAll(",\\s*,", ",");
        s = s.replaceAll("^[\\s,/]+|[\\s,/]+$", "").replaceAll("^e\\s+", "").replaceAll("\\s+e$", "");
        return s.trim();
    }

    /** The channels of "Globo (BA, SP e parte da rede), YouTube e Premiere": split at the commas, " e " and "/" outside parentheses. */
    private static List<String> splitChannels(String text) {
        List<String> parts = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        int depth = 0;
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            if (ch == '(') depth++;
            else if (ch == ')' && depth > 0) depth--;
            boolean cut = depth == 0 && (ch == ',' || ch == '/'
                    || (ch == '+' && i + 1 < text.length() && Character.isLetter(text.charAt(i + 1)))
                    || (ch == ' ' && text.startsWith(" e ", i)));
            if (cut) {
                parts.add(current.toString());
                current.setLength(0);
                if (ch == ' ') i += 2;
            } else {
                current.append(ch);
            }
        }
        parts.add(current.toString());
        return parts;
    }

    // MARK: - A finished game's highlights on YouTube

    private static final String[] YOUTUBE = {"com.google.android.youtube.tv", "com.google.android.youtube.tvunplugged"};
    private static final ExecutorService FINDER = Executors.newSingleThreadExecutor();
    private final Map<String, String> found = new HashMap<>();   // game → the video's address, for this run

    interface Found { void onUrl(String url); }

    /** The YouTube search for a game's highlights: what opens when no video could be picked. */
    static Channel searchHighlights(Game g) {
        boolean old = System.currentTimeMillis() - g.start > 60L * 24 * 3_600_000L;
        String url = "https://www.youtube.com/results?search_query=" + android.net.Uri.encode(g.home + " x " + g.away
                + (old && g.date.length() >= 4 ? " " + g.date.substring(0, 4) : "") + " melhores momentos" + (isChampions(g) ? " TNT Sports Brasil" : ""));
        return new Channel("YouTube", Channel.YOUTUBE, YOUTUBE, url);
    }

    private final Map<String, String> watchable = new HashMap<>();     // futnatv's video address → what to open instead, for this run

    /**
     * What a YouTube channel's click opens (worked out in the background; the answer on the main thread): futnatv.net's
     * video when it can be watched; when it can't (private, removed: the page's playability status says so), the first
     * search result with both clubs and "ao vivo" (or "live") in its title; else the search itself.
     */
    void liveVideo(final Channel c, final Found cb) {
        synchronized (watchable) {
            final String known = watchable.get(c.uri);
            if (known != null) {
                main.post(new Runnable() { @Override public void run() { cb.onUrl(known); } });
                return;
            }
        }
        FINDER.execute(new Runnable() {
            @Override public void run() {
                String open = c.uri;
                try {
                    String page = get(c.uri.replace("://youtube.com", "://www.youtube.com"));
                    java.util.regex.Matcher m = java.util.regex.Pattern.compile("\"playabilityStatus\":\\{\"status\":\"([A-Z_]+)\"").matcher(page);
                    String status = m.find() ? m.group(1) : "OK";
                    if (!status.equals("OK") && !status.equals("LIVE_STREAM_OFFLINE")) {      // a live not begun yet is still the right one
                        AppLog.w("football video " + c.uri + ": " + status + ", searching");
                        open = c.fallback;
                        Set<String> home = tokens(c.home), away = tokens(c.away);
                        String results = get(c.fallback);
                        List<Clip> clips = readResults(results);
                        AppLog.w("football video search: " + results.length() + " chars, " + clips.size() + " results"
                                + (clips.isEmpty() ? "" : ", first: " + clips.get(0).title) + "; home " + home + ", away " + away);
                        for (Clip clip : clips) {
                            Set<String> words = tokens(clip.title);
                            String t = normalize(clip.title);
                            if (similarity(home, words) >= 1.0 && similarity(away, words) >= 1.0 && (t.contains("ao vivo") || t.contains("live"))) {
                                open = "https://www.youtube.com/watch?v=" + clip.id;
                                break;
                            }
                        }
                    }
                    synchronized (watchable) {
                        watchable.put(c.uri, open);
                    }
                } catch (IOException e) {
                    AppLog.w("football video check: " + e.getMessage());
                }
                final String url = open;
                main.post(new Runnable() { @Override public void run() { cb.onUrl(url); } });
            }
        });
    }

    static Channel video(String url) {
        return new Channel("YouTube", Channel.YOUTUBE, YOUTUBE, url);
    }

    /**
     * Looks the game up on YouTube (in the background) and calls back, on the main thread, with the address of the best
     * highlights video, or null when none passed the checks: both teams in the title, the score (when the title has
     * one) the game's, published after the game and not a full match, a live show or a reaction.
     */
    void findHighlights(final Game g, final Found cb) {
        final String key = id(g);
        final String known;
        synchronized (found) {
            known = found.get(key);
        }
        if (known != null) {
            cb.onUrl(known.isEmpty() ? null : known);
            return;
        }
        FINDER.execute(new Runnable() {
            @Override public void run() {
                String url = null;
                try {
                    url = pickHighlights(g, System.currentTimeMillis());
                    AppLog.w("highlights: " + g.home + " x " + g.away + " -> " + url);
                } catch (IOException | RuntimeException e) {
                    AppLog.w("highlights: " + e.getMessage());
                    final String failed = url;
                    main.post(new Runnable() { @Override public void run() { cb.onUrl(failed); } });
                    return;      // a failure isn't remembered: the next click tries again
                }
                synchronized (found) {
                    found.put(key, url == null ? "" : url);
                }
                final String result = url;
                main.post(new Runnable() { @Override public void run() { cb.onUrl(result); } });
            }
        });
    }

    private static final class Clip {
        String id = "", title = "", length = "", published = "", owner = "";
    }

    private static String pickHighlights(Game g, long now) throws IOException {
        List<Clip> clips = new ArrayList<>();
        String year = g.date.length() >= 4 ? " " + g.date.substring(0, 4) : "";
        boolean old = now - g.start > 60L * 24 * 3_600_000L;
        // An old game is found by its year (and championship): the newest videos of two clubs are of their latest game
        String[] queries = old
                ? new String[] {g.home + " x " + g.away + year + " melhores momentos", g.home + " x " + g.away + year + " " + g.competition + " gols"}
                : new String[] {g.home + " x " + g.away + " melhores momentos", g.home + " " + g.away + " gols"};
        String[] own = broadcaster(g);
        if (own != null) {      // also ask for the broadcaster's own video (ESPN Brasil's, TNT Sports'...), which the plain searches may bury
            queries = java.util.Arrays.copyOf(queries, queries.length + 1);
            queries[queries.length - 1] = g.home + " x " + g.away + year + " melhores momentos " + own[0];
        }
        for (String query : queries) {
            clips.addAll(readResults(get("https://www.youtube.com/results?search_query=" + android.net.Uri.encode(query))));
        }
        Clip best = null;
        int bestScore = 0;
        Set<String> seen = new HashSet<>();
        for (Clip c : clips) {
            if (!seen.add(c.id)) continue;
            int s = rate(g, c, now);
            if (s > bestScore) {
                bestScore = s;
                best = c;
            }
        }
        return best != null && bestScore >= 55 ? "https://www.youtube.com/watch?v=" + best.id : null;
    }

    /**
     * The channel that showed the game in Brazil, whose highlights come first: its name for a search, then how its YouTube
     * channel is named (plain, padded). TNT Sports for the Champions League, which it holds; null when unknown.
     */
    static String[] broadcaster(Game g) {
        String b = " " + plain(g.broadcast) + " ";
        if (b.contains(" espn ") || b.contains(" disney ")) return new String[] {"ESPN Brasil", " espn "};
        if (b.contains(" tnt ") || b.contains(" max ") || b.contains(" hbo ") || isChampions(g)) return new String[] {"TNT Sports Brasil", " tnt sports "};
        if (b.contains(" caze") || b.contains(" cazetv ")) return new String[] {"CazéTV", " cazetv "};
        if (b.contains(" bandsports ") || b.contains(" band ")) return new String[] {"Band", " band "};
        if (b.contains(" sbt ")) return new String[] {"SBT", " sbt "};
        if (b.contains(" record ")) return new String[] {"Record", " record "};
        if (b.contains(" goat ")) return new String[] {"GOAT", " goat "};
        if (b.contains(" sportynet ")) return new String[] {"SportyNet", " sportynet "};
        return null;      // Globo, SporTV, Premiere: ge's videos already come first
    }

    /** UEFA's Champions League (not Asia's, not the women's). */
    private static boolean isChampions(Game g) {
        return g.competition.contains("Champions League") && !g.competition.contains("AFC") && !g.competition.contains("Feminin") && !g.competition.contains("(");
    }

    /** The videos of a YouTube results page (it embeds them as JSON), in the order shown. */
    private static List<Clip> readResults(String html) {
        List<Clip> out = new ArrayList<>();
        String marker = "\"videoRenderer\":{\"videoId\":\"";
        int at = html.indexOf(marker);
        java.util.regex.Pattern title = java.util.regex.Pattern.compile("\"title\":\\{\"runs\":\\[\\{\"text\":\"((?:[^\"\\\\]|\\\\.)*)\"");
        java.util.regex.Pattern length = java.util.regex.Pattern.compile("\"lengthText\":\\{.{0,300}?\"simpleText\":\"([0-9:]+)\"", java.util.regex.Pattern.DOTALL);
        java.util.regex.Pattern published = java.util.regex.Pattern.compile("\"publishedTimeText\":\\{\"simpleText\":\"((?:[^\"\\\\]|\\\\.)*)\"");
        java.util.regex.Pattern owner = java.util.regex.Pattern.compile("\"ownerText\":\\{\"runs\":\\[\\{\"text\":\"((?:[^\"\\\\]|\\\\.)*)\"");
        while (at >= 0 && out.size() < 40) {
            int from = at + marker.length();
            int next = html.indexOf(marker, from);
            String chunk = html.substring(from, next < 0 ? Math.min(html.length(), from + 9000) : Math.min(next, from + 9000));
            Clip c = new Clip();
            int quote = chunk.indexOf('"');
            c.id = quote > 0 ? chunk.substring(0, quote) : "";
            java.util.regex.Matcher m = title.matcher(chunk);
            if (m.find()) c.title = unescape(m.group(1));
            m = length.matcher(chunk);
            if (m.find()) c.length = m.group(1);
            m = published.matcher(chunk);
            if (m.find()) c.published = unescape(m.group(1));
            m = owner.matcher(chunk);
            if (m.find()) c.owner = unescape(m.group(1));
            if (c.id.length() == 11 && !c.title.isEmpty()) out.add(c);
            at = next;
        }
        return out;
    }

    private static String unescape(String s) {
        try {
            return new JSONObject("{\"t\":\"" + s + "\"}").getString("t");
        } catch (org.json.JSONException e) {
            return s;
        }
    }

    /** Lowercase, no accents, words separated by single spaces and the whole text between spaces (" real madrid "). */
    static String plain(String s) {
        String n = java.text.Normalizer.normalize(s.toLowerCase(Locale.ROOT), java.text.Normalizer.Form.NFD).replaceAll("\\p{M}+", "");
        return " " + n.replaceAll("[^a-z0-9]+", " ").trim() + " ";
    }

    private static final Set<String> TEAM_NOISE = new HashSet<>(java.util.Arrays.asList(
            "fc", "cf", "sc", "ac", "afc", "club", "clube", "de", "da", "do", "del", "la", "el", "the", "and", "sp", "rj", "mg", "rs"));

    /** The words of a team's name worth looking for in a title. */
    private static List<String> teamWords(String team) {
        List<String> out = new ArrayList<>();
        for (String w : plain(team).trim().split(" ")) if (w.length() >= 3 && !TEAM_NOISE.contains(w)) out.add(w);
        return out;
    }

    /**
     * Where the first word of the team's name sits in the title ("" -1 when none does). A title word counts when it starts
     * the team's word or the team's word starts it, from 4 letters: "Inter" for "Internazionale".
     */
    private static int firstAt(String title, List<String> words) {
        int best = -1, cursor = 0;
        for (String token : title.trim().split(" ")) {
            int index = title.indexOf(" " + token + " ", cursor);
            if (index < 0) continue;
            cursor = index + 1 + token.length();
            if (token.length() < 3) continue;
            for (String w : words) {
                boolean same = token.startsWith(w) || (token.length() >= 4 && w.startsWith(token));
                if (same && (best < 0 || index < best)) best = index;
            }
        }
        return best;
    }

    /** How good a result is for this game: 0 or less when it can't be it. */
    private static int rate(Game g, Clip c, long now) {
        String t = plain(c.title);
        String[] banned = {" ao vivo ", " live ", " pre jogo ", " pos jogo ", " coletiva ", " entrevista ", " reacao ", " reacoes ", " react ",
                " analise ", " palpite ", " palpites ", " bastidores ", " narracao ", " previa ", " escalacao ", " escalacoes ", " simulacao ",
                " efootball ", " ea fc ", " gameplay ", " pes ", " jogo completo ", " partida completa ", " full match ", " jogo inteiro ", " podcast ",
                " mesa redonda ", " debate ", " resenha ", " bolao ", " cortes "};
        for (String b : banned) if (t.contains(b)) return 0;
        // The video game ("FIFA 23"), not the federation's name ("Mundial de Clubes da FIFA 2022")
        if (java.util.regex.Pattern.compile("\\bfifa \\d\\d(?!\\d)").matcher(t).find()) return 0;
        String p = c.published.toLowerCase(Locale.ROOT);
        if (p.contains("transmit") || p.contains("streamed")) return 0;                // a live show, over now
        boolean keyword = t.contains(" melhores momentos ") || t.contains(" highlights ") || t.contains(" gols ") || t.contains(" gol ")
                || t.contains(" resumo ") || t.contains(" compacto ") || t.contains(" lances ") || t.contains(" best moments ")
                || t.contains(" resumen ") || t.contains(" goles ");
        // ESPN Brasil, ge and the like often title a highlights video without saying so ("NICOLAS JACKSON BRILHA, DESTRÓI MANCHESTER
        // CITY..."): from the channels worth preferring, a short video of both teams, after the game, is taken as one.
        int seconds = seconds(c.length);
        if (!keyword && !(ownerBonus(plain(c.owner)) >= 50 && seconds >= 120 && seconds <= 15 * 60)) return 0;
        // Both teams
        int home = firstAt(t, teamWords(g.home)), away = firstAt(t, teamWords(g.away));
        if (home < 0 || away < 0) return 0;
        int score = 30;
        // The score in the title, when there is one, is this game's (home's goals first when the home team comes first)
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("(\\d{1,2})\\s*(?:x|×|-|–|:)\\s*(\\d{1,2})").matcher(c.title.toLowerCase(Locale.ROOT));
        if (m.find() && g.homeGoals >= 0 && g.awayGoals >= 0) {
            int a = Integer.parseInt(m.group(1)), b = Integer.parseInt(m.group(2));
            // Who is on the left of the score: the one named first, unless only one is named after the score ("INTER FAZ DOIS
            // GOLAÇOS | FEYENOORD 0X3 INTER": Inter is named first in the title, but it's on the right of the score)
            String after = plain(c.title.toLowerCase(Locale.ROOT).substring(m.end()));
            boolean homeAfter = firstAt(after, teamWords(g.home)) >= 0, awayAfter = firstAt(after, teamWords(g.away)) >= 0;
            boolean homeFirst = homeAfter != awayAfter ? awayAfter : home <= away;
            if ((homeFirst ? a == g.homeGoals && b == g.awayGoals : a == g.awayGoals && b == g.homeGoals)) score += 25;
            else return 0;                                                              // another game of these two
        }
        // A year in the title that isn't the game's season (or the one before, for seasons that cross the new year)
        java.util.regex.Matcher years = java.util.regex.Pattern.compile("\\b(20\\d\\d)\\b").matcher(c.title);
        int year = g.date.length() >= 4 ? Integer.parseInt(g.date.substring(0, 4)) : 0;
        int month = g.date.length() >= 7 ? Integer.parseInt(g.date.substring(5, 7)) : 6;
        while (years.find()) {
            int y = Integer.parseInt(years.group(1));
            // The game's own year; the season that began the year before (a game of the first half) or ends the year after (second
            // half). Anything else is another season of the same two clubs, often with the same score.
            boolean ours = y == year || (y == year - 1 && month <= 6) || (y == year + 1 && month >= 7);
            if (year > 0 && !ours) return 0;
        }
        // Published after the game began (give or take), not in an older season
        double gameAge = (now - g.start) / 3_600_000.0;
        double videoAge = ageHours(p);
        // YouTube rounds an age down ("há 1 mês" is a month or more, never less), so a video whose age already tops the game's
        // was published before it: only a little give for the kickoff time
        if (videoAge >= 0 && videoAge - gameAge > 6) return 0;
        // ... and not published long after it (a video of a later game of the same two clubs, with the same score): highlights come
        // out the same day or within days, so the video can't be much younger than the game.
        if (videoAge >= 0 && gameAge - videoAge > Math.max(96, 2 * ageUnit(p))) return 0;
        if (videoAge >= 0) score += Math.max(0, 20 - (int) Math.min(20, videoAge / 6));
        // Length: highlights are minutes long, a full match more than an hour
        if (seconds > 0 && (seconds < 90 || seconds > 25 * 60)) return 0;
        if (seconds >= 180 && seconds <= 12 * 60) score += 10;
        // Whose video: Globo Esporte (ge) first, then CazéTV, then ESPN and the other Brazilian sports channels, then the rest
        score += ownerBonus(plain(c.owner));
        if (t.contains(" melhores momentos ") || t.contains(" highlights ")) score += 10;
        String[] own = broadcaster(g);
        boolean ours = own != null && (" " + plain(c.owner) + " ").contains(own[1]);
        // One goal's clip ("GABI, O GOL, ...") isn't the game's highlights: it only wins when nothing better turns up
        boolean whole = t.contains(" melhores momentos ") || t.contains(" highlights ") || t.contains(" gols ") || t.contains(" resumo ")
                || t.contains(" compacto ") || t.contains(" best moments ") || t.contains(" resumen ") || t.contains(" goles ")
                // The broadcaster's videos ("JUVENTUS SOFRE COM EXPULSÃO BIZARRA... E PERDE PARA O COMO") often say none of that:
                // minutes long is the game's
                || (ours && seconds >= 150);
        if (!whole) score -= 20;
        // The channel that showed it in Brazil (ESPN Brasil for ESPN's games, TNT Sports for the Champions League) comes before every other
        else if (ours) score += 200;
        return score;
    }

    /** 100 for ge, 75 for CazéTV, 50 for ESPN and the other Brazilian sports channels, 15 for the leagues' own channels, else 0. */
    static int ownerBonus(String owner) {
        String[][] tiers = {
            {"100", " ge tv ", " ge ", " globo esporte ", " ge globo "},
            {"75", " cazetv ", " caze tv "},
            {"50", " espn brasil ", " espn ", " sportv ", " tnt sports brasil ", " tnt sports ", " band sports ", " bandsports ", " fox sports ",
                    " uol esporte ", " lance ", " globoplay ", " premiere ", " record ", " sbt sports ", " disney ", " star "},
            {"15", " premier league ", " laliga ", " serie a ", " dazn ", " uefa ", " conmebol ", " bundesliga ", " libertadores ", " paramount ",
                    " mls ", " major league soccer ", " ligue 1 ", " liga profesional ", " tyc sports ", " fox deportes "},
        };
        for (String[] tier : tiers) {
            for (int i = 1; i < tier.length; i++) if (owner.contains(tier[i])) return Integer.parseInt(tier[0]);
        }
        return 0;
    }

    /** "há 2 h", "há 3 dias", "há 1 semana": roughly how many hours ago (the low end of what it says); -1 when it can't be read. */
    private static double ageHours(String published) {
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("(\\d+)\\s*(segundo|seg|min|minuto|h|hora|dia|d|semana|sem|mes|mês|meses|ano|a)").matcher(published);
        if (!m.find()) return -1;
        int n = Integer.parseInt(m.group(1));
        switch (m.group(2)) {
            case "segundo": case "seg": return n / 3600.0;
            case "min": case "minuto": return n / 60.0;
            case "h": case "hora": return n;
            case "dia": case "d": return n * 24.0;
            case "semana": case "sem": return n * 168.0;
            case "mes": case "mês": case "meses": return n * 720.0;
            default: return n * 8760.0;
        }
    }

    /** How coarse the age text is, in hours: "há 3 dias" is right to within a day, "há 1 ano" to within a year. */
    private static double ageUnit(String published) {
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("\\d+\\s*(segundo|seg|min|minuto|h|hora|dia|d|semana|sem|mes|mês|meses|ano|a)").matcher(published);
        if (!m.find()) return 8760;
        switch (m.group(1)) {
            case "segundo": case "seg": case "min": case "minuto": case "h": case "hora": return 1;
            case "dia": case "d": return 24;
            case "semana": case "sem": return 168;
            case "mes": case "mês": case "meses": return 720;
            default: return 8760;
        }
    }

    private static int seconds(String length) {
        if (length == null || length.isEmpty()) return 0;
        int total = 0;
        for (String part : length.split(":")) {
            try {
                total = total * 60 + Integer.parseInt(part);
            } catch (NumberFormatException e) {
                return 0;
            }
        }
        return total;
    }

    /** "Globo (PA, RJ e parte da rede)": it only airs in those states (and some affiliates); not in the viewer's one, it isn't offered. */
    private static void applyRegion(Channel c) {
        int open = c.name.indexOf('('), close = c.name.lastIndexOf(')');
        if (open < 0 || close < open) return;
        String inside = c.name.substring(open + 1, close);
        List<String> states = new ArrayList<>();
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("\\b[A-Z]{2}\\b").matcher(inside);
        while (m.find()) states.add(m.group());
        String mine = userState();
        if (states.isEmpty() || mine.isEmpty() || states.contains(mine)) return;
        c.unavailable = true;
        c.note = "só em " + android.text.TextUtils.join(", ", states) + (inside.toLowerCase(Locale.ROOT).contains("rede") ? " e parte da rede" : "");
    }

    /** The viewer's state (two letters), from the city in config.properties ("Rio de Janeiro", or "Campinas, SP"); "" when unknown. */
    static String userState() {
        String city = Config.CITY.toLowerCase(Locale.ROOT).trim();
        java.util.regex.Matcher m = java.util.regex.Pattern.compile(",\\s*([a-z]{2})$").matcher(city);
        if (m.find()) return m.group(1).toUpperCase(Locale.ROOT);
        String[][] known = {{"rio de janeiro", "RJ"}, {"niterói", "RJ"}, {"niteroi", "RJ"}, {"são paulo", "SP"}, {"sao paulo", "SP"},
                {"campinas", "SP"}, {"santos", "SP"}, {"belo horizonte", "MG"}, {"salvador", "BA"}, {"brasília", "DF"}, {"brasilia", "DF"},
                {"curitiba", "PR"}, {"porto alegre", "RS"}, {"recife", "PE"}, {"fortaleza", "CE"}, {"belém", "PA"}, {"belem", "PA"},
                {"manaus", "AM"}, {"goiânia", "GO"}, {"goiania", "GO"}, {"florianópolis", "SC"}, {"florianopolis", "SC"},
                {"vitória", "ES"}, {"vitoria", "ES"}, {"natal", "RN"}, {"são luís", "MA"}, {"são luis", "MA"}, {"maceió", "AL"},
                {"maceio", "AL"}, {"joão pessoa", "PB"}, {"joao pessoa", "PB"}, {"teresina", "PI"}, {"aracaju", "SE"},
                {"cuiabá", "MT"}, {"cuiaba", "MT"}, {"campo grande", "MS"}, {"porto velho", "RO"}, {"rio branco", "AC"},
                {"macapá", "AP"}, {"macapa", "AP"}, {"boa vista", "RR"}, {"palmas", "TO"}};
        for (String[] k : known) if (city.equals(k[0])) return k[1];
        return "";
    }

    // MARK: - A club's next game in one competition (OK on a club of a table)

    /** How many coming games the club's window lists. */
    static final int NEXT_GAMES = 3;
    private final Map<String, List<Game>> nextGames = new HashMap<>();
    private final Map<String, Long> nextGamesAt = new HashMap<>();
    private final Set<String> nextLoading = new java.util.HashSet<>();

    /**
     * The club's next games in that competition from ESPN's calendar of the club in that league, soonest first (empty: none
     * left), or null while they are being fetched (`done` runs on the main thread when they arrive). Kept for half an hour.
     */
    List<Game> nextOf(final String league, final String teamId, final String competition, final Runnable done) {
        final String key = league + "/" + teamId;
        synchronized (nextGames) {
            Long at = nextGamesAt.get(key);
            List<Game> have = nextGames.get(key);
            if (at != null && System.currentTimeMillis() - at < 30 * 60_000L) return have;
            if (!nextLoading.add(key)) return have;
            TABLE_LOADER.execute(new Runnable() {
                @Override public void run() {
                    List<Game> found = null;
                    boolean ok = false;
                    try {
                        found = readNext(get("https://site.api.espn.com/apis/site/v2/sports/soccer/" + league + "/teams/" + teamId
                                + "/schedule?fixture=true"), competition);
                        ok = true;
                    } catch (IOException | org.json.JSONException | java.text.ParseException | RuntimeException e) {
                        AppLog.w("football next game " + key + ": " + e.getMessage());
                    }
                    synchronized (nextGames) {
                        nextLoading.remove(key);
                        if (ok) {
                            nextGames.put(key, found);
                            nextGamesAt.put(key, System.currentTimeMillis());
                        }
                    }
                    if (done != null) main.post(done);
                }
            });
            return have;
        }
    }

    private static List<Game> readNext(String json, String competition) throws org.json.JSONException, java.text.ParseException {
        JSONArray events = new JSONObject(json).optJSONArray("events");
        SimpleDateFormat day = new SimpleDateFormat("yyyy-MM-dd", Locale.US), clock = new SimpleDateFormat("HH'h'mm", Locale.US);
        day.setTimeZone(BRASILIA);
        clock.setTimeZone(BRASILIA);
        SimpleDateFormat iso = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm'Z'", Locale.US);
        iso.setTimeZone(TimeZone.getTimeZone("UTC"));
        List<Game> out = new ArrayList<>();
        for (int i = 0; events != null && i < events.length(); i++) {
            JSONObject e = events.getJSONObject(i);
            JSONObject comp = e.getJSONArray("competitions").getJSONObject(0);
            if (!"pre".equals(comp.getJSONObject("status").getJSONObject("type").optString("state"))) continue;
            Game g = new Game();
            g.start = iso.parse(e.getString("date")).getTime();
            g.date = day.format(g.start);
            g.time = clock.format(g.start);
            g.competition = competition;
            JSONArray teams = comp.getJSONArray("competitors");
            for (int t = 0; t < teams.length(); t++) {
                JSONObject team = teams.getJSONObject(t);
                JSONObject info = team.getJSONObject("team");
                JSONArray logos = info.optJSONArray("logos");
                String logo = logos != null && logos.length() > 0 ? logos.getJSONObject(0).optString("href", "") : info.optString("logo", "");
                if ("home".equals(team.optString("homeAway"))) {
                    g.home = info.optString("displayName");
                    g.homeLogo = logo;
                } else {
                    g.away = info.optString("displayName");
                    g.awayLogo = logo;
                }
            }
            if (g.home.isEmpty() || g.away.isEmpty()) continue;
            out.add(g);
        }
        Collections.sort(out, new Comparator<Game>() {
            @Override public int compare(Game a, Game b) { return Long.compare(a.start, b.start); }
        });
        return new ArrayList<>(out.subList(0, Math.min(NEXT_GAMES, out.size())));
    }

    // MARK: - A league's rounds (the games of a table's competition, a round at a time)

    /** A league's games around today, in rounds: ESPN numbers none, so a round is the games until a club plays again. */
    static final class RoundSet {
        final List<List<Game>> rounds = new ArrayList<>();
        int current;        // the first round with a game still to play (or the last one)
        long at;
        String[] labels;    // "14ª Rodada" for each round, once known
        long labelsTried;
    }

    private static String leagueId(String competition) {
        for (String[] l : TABLE_LEAGUES) if (competition.contains(l[0])) return l[1];
        return null;
    }

    /** One request a day (six at a time) for the days `from` to `to` from today; `ok[0]` is false when none came. */
    private List<Ev> readDays(String league, int from, int to, boolean[] ok) {
        List<Ev> events = new ArrayList<>();
        ExecutorService pool = Executors.newFixedThreadPool(6);
        try {
            SimpleDateFormat key = new SimpleDateFormat("yyyyMMdd", Locale.US);
            key.setTimeZone(BRASILIA);
            List<java.util.concurrent.Future<List<Ev>>> days = new ArrayList<>();
            long now = System.currentTimeMillis();
            for (int d = from; d <= to; d++) {
                final String url = LEAGUE_SCORES + league + "/scoreboard?limit=300&dates=" + key.format(now + d * 24 * 3_600_000L);
                days.add(pool.submit(new java.util.concurrent.Callable<List<Ev>>() {
                    @Override public List<Ev> call() throws IOException { return readScores(url); }
                }));
            }
            Set<String> seen = new HashSet<>();
            ok[0] = false;
            for (java.util.concurrent.Future<List<Ev>> f : days) {
                try {
                    for (Ev e : f.get()) if (seen.add(e.start + e.homeName + e.awayName)) events.add(e);
                    ok[0] = true;
                } catch (InterruptedException | java.util.concurrent.ExecutionException e) {
                    AppLog.w("football rounds " + league + ": " + e.getMessage());
                }
            }
        } finally {
            pool.shutdown();
        }
        return events;
    }

    private final Map<String, RoundSet> roundSets = new HashMap<>();
    private final Set<String> roundsLoading = new HashSet<>();

    /** Whether a round view makes sense: the competitions whose table comes from ESPN's standings. */
    static boolean hasRounds(String competition) {
        if (womenOrYouth(competition) || competition.contains("(")) return false;
        for (String[] l : TABLE_LEAGUES) if (competition.contains(l[0])) return true;
        return false;
    }

    RoundSet rounds(String competition) {
        synchronized (roundSets) {
            return roundSets.get(competition);
        }
    }

    /** Reads 13 days back and 14 ahead of the competition (one request a day) and groups them in rounds; kept for two minutes. */
    void loadRounds(final String competition, final Runnable done) {
        String id = null;
        for (String[] l : TABLE_LEAGUES) {
            if (competition.contains(l[0])) {
                id = l[1];
                break;
            }
        }
        if (id == null) return;
        final String league = id;
        synchronized (roundSets) {
            RoundSet have = roundSets.get(competition);
            if (have != null && System.currentTimeMillis() - have.at < 2 * 60_000L) return;
            if (!roundsLoading.add(competition)) return;
        }
        TABLE_LOADER.execute(new Runnable() {
            @Override public void run() {
                RoundSet out = null;
                try {
                    boolean[] ok = new boolean[1];
                    List<Ev> events = readDays(league, -9, 21, ok);
                    if (ok[0]) out = groupRounds(competition, events);
                } finally {
                    synchronized (roundSets) {
                        roundsLoading.remove(competition);
                        if (out != null) roundSets.put(competition, out);
                    }
                    if (done != null) main.post(done);
                }
            }
        });
    }

    private RoundSet groupRounds(String competition, List<Ev> events) {
        // The clubs' names as the table writes them, so the round and the table agree
        Map<String, String> names = new HashMap<>();
        Table t = table(competition);
        if (t != null) for (List<Standing> g : t.groups) for (Standing s : g) if (!s.id.isEmpty()) names.put(s.id, s.team);
        Collections.sort(events, new Comparator<Ev>() {
            @Override public int compare(Ev a, Ev b) { return Long.compare(a.start, b.start); }
        });
        SimpleDateFormat day = new SimpleDateFormat("yyyy-MM-dd", Locale.US), clock = new SimpleDateFormat("HH'h'mm", Locale.US);
        day.setTimeZone(BRASILIA);
        clock.setTimeZone(BRASILIA);
        RoundSet set = new RoundSet();
        set.at = System.currentTimeMillis();
        List<Game> round = new ArrayList<>();
        Set<String> clubs = new HashSet<>();
        for (Ev e : events) {
            if (e.state == POSTPONED) continue;
            String h = e.homeId.isEmpty() ? e.homeName : e.homeId, a = e.awayId.isEmpty() ? e.awayName : e.awayId;
            if (clubs.contains(h) || clubs.contains(a)) {      // a club plays again: the next round starts here
                set.rounds.add(round);
                round = new ArrayList<>();
                clubs.clear();
            }
            clubs.add(h);
            clubs.add(a);
            Game g = new Game();
            g.start = e.start;
            g.date = day.format(e.start);
            g.time = clock.format(e.start);
            g.competition = competition;
            g.home = names.containsKey(e.homeId) ? names.get(e.homeId) : e.homeName;
            g.away = names.containsKey(e.awayId) ? names.get(e.awayId) : e.awayName;
            g.homeLogo = e.homeLogo;
            g.awayLogo = e.awayLogo;
            g.status = e.state;
            g.homeGoals = e.homeScore;
            g.awayGoals = e.awayScore;
            g.minute = e.minute;
            round.add(g);
        }
        if (!round.isEmpty()) set.rounds.add(round);
        rejoin(set.rounds);
        // The window cuts the first and the last round short: leave one out when it has fewer games than the fullest round
        int most = 0;
        for (List<Game> r : set.rounds) most = Math.max(most, r.size());
        if (set.rounds.size() > 2 && set.rounds.get(set.rounds.size() - 1).size() < most) set.rounds.remove(set.rounds.size() - 1);
        // The current round (the first with a game still to play) and the ones after it; nothing before
        int first = -1;
        for (int i = 0; i < set.rounds.size() && first < 0; i++) {
            for (Game g : set.rounds.get(i)) if (g.status != FINISHED) first = i;
        }
        if (first < 0) {        // everything read is over: the season has ended, so no round is current
            set.rounds.clear();
            return set;
        }
        set.rounds.subList(0, first).clear();
        set.current = 0;
        return set;
    }

    /**
     * A game played on its own, out of its round (Rayo x Athletic on a Wednesday), makes a club "play again" too soon and
     * cuts the next round short. So the games of a piece smaller than half a round go to the neighbouring round where
     * neither club plays; one that fits in none is the game out of its round, and is left out.
     */
    private static void rejoin(List<List<Game>> rounds) {
        int most = 0;
        for (List<Game> r : rounds) most = Math.max(most, r.size());
        for (int i = 0; i < rounds.size(); i++) {
            List<Game> piece = rounds.get(i);
            if (piece.size() * 2 >= most) continue;
            List<Game> before = i > 0 ? rounds.get(i - 1) : null, after = i + 1 < rounds.size() ? rounds.get(i + 1) : null;
            // The last piece may only be a round the days read cut short: with no round after it, it stays as it is
            if (after == null) continue;
            for (Game g : piece) {
                if (free(after, g)) after.add(g);
                else if (before != null && free(before, g)) before.add(g);
            }
            rounds.remove(i--);
        }
        for (List<Game> r : rounds) {
            Collections.sort(r, new Comparator<Game>() {
                @Override public int compare(Game a, Game b) { return Long.compare(a.start, b.start); }
            });
        }
    }

    /** Whether neither of the game's clubs plays in the round. */
    private static boolean free(List<Game> round, Game g) {
        for (Game o : round) {
            if (o.home.equals(g.home) || o.home.equals(g.away) || o.away.equals(g.home) || o.away.equals(g.away)) return false;
        }
        return true;
    }

    /** A round's name: the schedule's own for the rounds it covers, and the others counted from one of those; "" when none is known. */
    String roundLabel(String competition, RoundSet set, int idx) {
        if (set.labels == null || set.labels.length != set.rounds.size()) {
            long now = System.currentTimeMillis();
            if (set.labels == null && now - set.labelsTried < 5_000L) return "";
            set.labelsTried = now;
            int anchor = -1, number = 0;
            for (int i = 0; i < set.rounds.size() && anchor < 0; i++) {
                String n = roundName(competition, set.rounds.get(i));
                if (n.isEmpty()) continue;
                try {
                    number = Integer.parseInt(n.substring(0, n.indexOf('ª')).trim());
                    anchor = i;
                } catch (RuntimeException e) {
                    // not a number: try the next round
                }
            }
            if (anchor < 0) return "";
            String[] l = new String[set.rounds.size()];
            for (int i = 0; i < l.length; i++) l[i] = number + (i - anchor) >= 1 ? (number + (i - anchor)) + "ª Rodada" : "";
            set.labels = l;
        }
        return idx >= 0 && idx < set.labels.length ? set.labels[idx] : "";
    }

    /** The round's number ("14ª Rodada") when the schedule names it for a game of this round; else "". */
    String roundName(String competition, List<Game> round) {
        for (Game g : round) {
            for (Game o : all) {
                if (o.competition.equals(competition) && !o.round.isEmpty() && o.round.endsWith("ª Rodada")
                        && Math.abs(o.start - g.start) < 3 * 3_600_000L && sameClub(o.home, g.home)) return o.round;
            }
        }
        return "";
    }

    // MARK: - League tables (ESPN's standings; TheSportsDB for the leagues ESPN has no table for)

    /** One club's line in a table. */
    static final class Standing {
        String team = "", logo = "", zone = "", id = "";     // id: ESPN's, for the club's calendar
        int rank, played, win, draw, loss, goalsFor, goalsAgainst, diff, points, color;   // color: ARGB of the zone's mark, 0 for none
        boolean live;       // playing now: this line already counts the game's score so far
        int pair;           // with `live`: 1, 2, 3... the same number for the two clubs of one game

        Standing copy() {
            Standing s = new Standing();
            s.pair = pair; s.live = live;
            s.team = team; s.logo = logo; s.zone = zone; s.id = id;
            s.rank = rank; s.played = played; s.win = win; s.draw = draw; s.loss = loss;
            s.goalsFor = goalsFor; s.goalsAgainst = goalsAgainst; s.diff = diff; s.points = points; s.color = color;
            return s;
        }
    }

    /** A competition's table: one group, or several (conferences, cup groups). */
    static final class Table {
        final List<String> names = new ArrayList<>();
        final List<List<Standing>> groups = new ArrayList<>();
        long at;
        String league = "";     // ESPN's id of the league, when the table came from ESPN
        String stale = "";      // ESPN still serves an older edition (Euro 2024, say): its name; the table is left empty
    }

    /** The competition's name (or a word of it) and ESPN's league id; the first match wins. */
    private static final String[][] TABLE_LEAGUES = {
        {"Eliminatórias da Eurocopa", "uefa.euroq"}, {"Eliminatórias da Copa - América do Sul", "fifa.worldq.conmebol"},
        {"Eliminatórias da Copa - Europa", "fifa.worldq.uefa"}, {"Eliminatórias da Copa - CONCACAF", "fifa.worldq.concacaf"},
        {"Eliminatórias da Copa - Ásia", "fifa.worldq.afc"}, {"Eliminatórias da Copa - África", "fifa.worldq.caf"},
        {"CONCACAF Nations League", "concacaf.nations.league"}, {"UEFA Nations League", "uefa.nations"},
        {"AFC Champions League", "afc.champions"}, {"Série A", "bra.1"}, {"Série B", "bra.2"}, {"Série C", "bra.3"},
        {"Série D", "bra.4"}, {"Campeonato Carioca", "bra.camp.carioca"}, {"Campeonato Paulista", "bra.camp.paulista"},
        {"AFC Champions League", "afc.champions"}, {"Champions League", "uefa.champions"}, {"Europa League", "uefa.europa"}, {"Conference League", "uefa.europa.conf"},
        {"Libertadores", "conmebol.libertadores"}, {"Sul-Americana", "conmebol.sudamericana"}, {"Eurocopa", "uefa.euro"},
        {"Copa América", "conmebol.america"}, {"Copa Africana", "caf.nations"}, {"MLS", "usa.1"},
        {"Alemão", "ger.1"}, {"Espanhol", "esp.1"}, {"Inglês", "eng.1"}, {"Italiano", "ita.1"}, {"Francês", "fra.1"},
        {"Português", "por.1"}, {"Neerlandês", "ned.1"}, {"Belga", "bel.1"}, {"Turco", "tur.1"}, {"Escocês", "sco.1"},
        {"Sueco", "swe.1"}, {"Dinamarquês", "den.1"}, {"Argentino", "arg.1"}, {"Mexicano", "mex.1"}, {"Uruguaio", "uru.1"},
        {"Japonês", "jpn.1"}, {"Saudita", "ksa.1"}, {"Grego", "gre.1"}, {"Norueguês", "nor.1"},
    };
    /** TheSportsDB's league id, for the leagues ESPN has no table for. */
    private static final String[][] TABLE_LEAGUES_DB = {{"Tcheco", "4631"}};

    private static final String[][] ZONES = {
        {"Champions League qualifying", "Pré-Champions"}, {"Europa League qualifying", "Pré-Europa League"},
        {"Conference League qualifying", "Pré-Conference"}, {"Champions League", "Champions League"}, {"Europa League", "Europa League"},
        {"Conference League", "Conference League"}, {"Relegation playoff", "Playoff de rebaixamento"}, {"Relegat", "Rebaixamento"},
        {"Qualifies for playoffs", "Playoff"}, {"Qualifies for round of 16", "Oitavas de final"}, {"Qualifies for Round of 16", "Oitavas de final"},
        {"playoffs - seeded", "Playoff (cabeça de chave)"}, {"playoffs - unseeded", "Playoff"}, {"Eliminated", "Eliminado"},
        {"Sudamericana KO", "Playoff Sul-Americana"}, {"KO Playoffs", "Playoff de mata-mata"},
        {"Wild Card", "Playoff (wild card)"}, {"Best-of-3", "Playoff (1ª rodada)"}, {"MLS Cup Playoffs", "Playoff"}, {"Championship playoffs", "Fase final"}, {"European playoffs", "Playoff europeu"},
        {"Promoted", "Acesso"}, {"Promotion playoff", "Playoff de acesso"},
        {"Promotion", "Acesso"}, {"Championship", "Fase final"}, {"Libertadores", "Libertadores"}, {"Sudamericana", "Sul-Americana"},
        {"Sul-Americana", "Sul-Americana"}, {"Play-off", "Playoff"}, {"Playoff", "Playoff"}, {"Round of 16", "Oitavas"},
        {"Knockout", "Mata-mata"}, {"Qualification", "Classificação"}, {"Qualified", "Classificado"}, {"Final", "Fase final"},
    };

    private final Map<String, Table> tables = new HashMap<>();
    private static final ExecutorService TABLE_LOADER = Executors.newSingleThreadExecutor();

    /** Whether there is a table to show for this competition (not for cups that are knockouts only, or leagues with no source). */
    /** Whether the competition's table is fetched only when it is opened, not again while it stays open (the Czech league's). */
    static boolean onOpenOnly(String competition) {
        return competition.contains("Tcheco");
    }

    static boolean hasTable(String competition) {
        if (womenOrYouth(competition)) return false;
        for (String[] l : TABLE_LEAGUES) if (competition.contains(l[0])) return !competition.contains("(");
        for (String[] l : TABLE_LEAGUES_DB) if (competition.contains(l[0])) return true;
        return false;
    }

    /** What was last fetched for the competition; null until the first fetch ends. */
    Table table(String competition) {
        Table t;
        synchronized (tables) {
            t = tables.get(competition);
        }
        return t == null || t.groups.isEmpty() ? t : withLive(competition, t);
    }

    private static final class LiveTable {
        Table source, shown;
        long scoresAt;
    }
    private final Map<String, LiveTable> liveTables = new HashMap<>();
    private final Map<String, Integer> playedBefore = new HashMap<>();      // a game seen live -> the home club's games in the standings then

    /** The table as the standings give it, plus the games playing now at their score so far (cached until either changes). */
    private Table withLive(String competition, Table source) {
        LiveTable cache = liveTables.get(competition);
        if (cache != null && cache.source == source && cache.scoresAt == scoresAt) return cache.shown;
        List<Game> running = new ArrayList<>();
        List<Game> ended = new ArrayList<>();
        for (Game g : all) {
            if (g.homeGoals < 0 || g.awayGoals < 0 || !g.competition.equals(competition)) continue;
            if (g.status == LIVE) running.add(g);
            else if (g.status == FINISHED && g.scored && source.at < g.start + GAME_MS) ended.add(g);     // over, and maybe not in the standings yet
        }
        running.addAll(ended);
        Table shown = source;
        if (!running.isEmpty()) {
            Table out = new Table();
            out.at = source.at;
            out.stale = source.stale;
            out.league = source.league;
            out.names.addAll(source.names);
            boolean any = false;
            for (List<Standing> group : source.groups) {
                List<Standing> rows = new ArrayList<>();
                for (Standing s : group) rows.add(s.copy());
                boolean changed = false;
                for (Game g : running) {
                    Standing home = find(rows, g.homeId, g.home), away = find(rows, g.awayId, g.away);
                    if (home == null || away == null || home == away) continue;
                    boolean now = g.status == LIVE;
                    String key = competition + "|" + g.home + "|" + g.away + "|" + g.date;
                    Integer before = playedBefore.get(key);
                    if (now && before == null) playedBefore.put(key, home.played);
                    if (!now && before != null && home.played > before) continue;     // over, and already in the standings
                    count(home, g.homeGoals, g.awayGoals, now);
                    count(away, g.awayGoals, g.homeGoals, now);
                    if (now) home.pair = away.pair = running.indexOf(g) + 1;
                    changed = true;
                }
                if (changed) {
                    any = true;
                    final boolean winsFirst = competition.contains("Série");     // the Brazilian leagues break ties by wins before the goal difference
                    List<String> zone = new ArrayList<>();
                    int[] color = new int[rows.size()];
                    for (int i = 0; i < rows.size(); i++) {     // the zones belong to the positions, not to the clubs
                        zone.add(rows.get(i).zone);
                        color[i] = rows.get(i).color;
                    }
                    Collections.sort(rows, new Comparator<Standing>() {
                        @Override public int compare(Standing a, Standing b) {
                            if (a.points != b.points) return Integer.compare(b.points, a.points);
                            if (winsFirst && a.win != b.win) return Integer.compare(b.win, a.win);
                            if (a.diff != b.diff) return Integer.compare(b.diff, a.diff);
                            if (a.goalsFor != b.goalsFor) return Integer.compare(b.goalsFor, a.goalsFor);
                            return Integer.compare(a.rank, b.rank);
                        }
                    });
                    for (int i = 0; i < rows.size(); i++) {
                        rows.get(i).rank = i + 1;
                        rows.get(i).zone = zone.get(i);
                        rows.get(i).color = color[i];
                    }
                }
                out.groups.add(rows);
            }
            if (any) shown = out;
        }
        LiveTable entry = new LiveTable();
        entry.source = source;
        entry.shown = shown;
        entry.scoresAt = scoresAt;
        liveTables.put(competition, entry);
        return shown;
    }

    /** Adds a game's score so far to a club's line. */
    private static void count(Standing s, int goalsFor, int goalsAgainst, boolean live) {
        if (live) s.live = true;
        s.played++;
        s.goalsFor += goalsFor;
        s.goalsAgainst += goalsAgainst;
        s.diff += goalsFor - goalsAgainst;
        if (goalsFor > goalsAgainst) { s.win++; s.points += 3; }
        else if (goalsFor == goalsAgainst) { s.draw++; s.points++; }
        else s.loss++;
    }

    private final Map<String, Long> rankAsked = new HashMap<>();

    /**
     * Fills in the clubs' places for a game's card, from the competition's table with the games being played counted in.
     * Only during a game, in a league round or a group (not a knockout), and from the third round on. Fetches the
     * table when it is missing or old (every 5 minutes), and `redraw` runs when it lands.
     */
    void ranks(Game g, Runnable redraw) {
        if (g.status != LIVE) {      // only while the game is on
            g.homeRank = g.awayRank = null;
            return;
        }
        String comp = g.competition;
        if (!hasTable(comp) || onOpenOnly(comp)) return;
        Table source;
        synchronized (tables) {
            source = tables.get(comp);
        }
        long now = System.currentTimeMillis();
        long every = 5 * 60_000L;
        if (source == null || now - source.at > every) {
            Long asked = rankAsked.get(comp);
            if (asked == null || now - asked > 2 * 60_000L) {
                rankAsked.put(comp, now);
                loadTable(comp, redraw);
            }
        }
        Table shown = source == null || source.groups.isEmpty() ? null : withLive(comp, source);
        if (shown == g.rankOf) return;
        g.rankOf = shown;
        g.homeRank = g.awayRank = null;
        if (shown == null || knockout(g.round)) return;
        for (int i = 0; i < shown.groups.size() && i < source.groups.size(); i++) {
            Standing h = find(shown.groups.get(i), g.homeId, g.home), a = find(shown.groups.get(i), g.awayId, g.away);
            if (h == null || a == null) continue;       // both in the same group, or it is not a game of this table
            Standing h0 = find(source.groups.get(i), g.homeId, g.home), a0 = find(source.groups.get(i), g.awayId, g.away);
            if (h0 == null || a0 == null || h0.played < 2 || a0.played < 2) return;     // the first rounds say little
            g.homeRank = rank(h, h0.rank - h.rank);
            g.awayRank = rank(a, a0.rank - a.rank);
            return;
        }
    }

    /**
     * The club's line: by ESPN's id when both have it, else by name: of the ones that match, the one with the most words in
     * common ("Bayer Leverkusen" also matches "Bayern", "AC Milan" "Inter Milan").
     */
    private static Standing find(List<Standing> rows, String id, String club) {
        if (!id.isEmpty() && !id.startsWith("db") && !rows.isEmpty() && !rows.get(0).id.isEmpty()) {
            for (Standing s : rows) if (s.id.equals(id)) return s;
            return null;        // not in this group
        }
        Set<String> words = tokens(club);
        Standing best = null;
        double bestShare = -1;
        for (Standing s : rows) {
            Set<String> team = tokens(s.team);
            if (similarity(team, words) < 1.0) continue;
            int common = 0;
            for (String t : team) if (words.contains(t)) common++;
            double share = (double) common / (team.size() + words.size() - common);
            if (share > bestShare) {
                best = s;
                bestShare = share;
            }
        }
        return best;
    }

    private static Rank rank(Standing s, int change) {
        Rank r = new Rank();
        r.pos = s.rank;
        r.change = change;
        r.color = s.color;
        r.text = s.rank + "º";
        r.move = change > 0 ? "▲" + change : change < 0 ? "▼" + (-change) : "";
        return r;
    }

    private static final String[] KNOCKOUT_WORDS = {"final", "oitavas", "quartas", "semi", "avos", "playoff", "play-off", "mata-mata", "eliminat", "repescagem", "liguilla", "decis"};

    /** A knockout game, by its round's name ("Quartas de final", "Oitavas", "Playoff"...): no place in a table. */
    static boolean knockout(String round) {
        String r = round.toLowerCase(Locale.ROOT);
        for (String w : KNOCKOUT_WORDS) {
            if (r.contains(w)) return true;
        }
        return false;
    }

    /** Fetches the table in the background; `done` runs on the main thread when it lands (or fails: the old table stays). */
    void loadTable(final String competition, final Runnable done) {
        TABLE_LOADER.execute(new Runnable() {
            @Override public void run() {
                try {
                    Table t = fetchTable(competition);
                    if (t != null && (!t.groups.isEmpty() || !t.stale.isEmpty())) {
                        synchronized (tables) {
                            tables.put(competition, t);
                        }
                    }
                } catch (IOException | org.json.JSONException e) {
                    AppLog.w("football table " + competition + ": " + e.getMessage());
                    synchronized (tables) {      // never fetched: the window says it is unavailable, not "loading" for good
                        if (!tables.containsKey(competition)) {
                            Table none = new Table();
                            none.at = System.currentTimeMillis();
                            tables.put(competition, none);
                        }
                    }
                }
                if (done != null) main.post(done);
            }
        });
    }

    private Table fetchTable(String competition) throws IOException, org.json.JSONException {
        for (String[] l : TABLE_LEAGUES) {
            if (competition.contains(l[0])) {
                String json = get("https://site.api.espn.com/apis/v2/sports/soccer/" + l[1] + "/standings");
                String old = olderEdition(json);
                if (old != null) {
                    Table gone = new Table();
                    gone.at = System.currentTimeMillis();
                    // ESPN names it in English ("2025 Africa Cup of Nations"): our name and its year instead
                    java.util.regex.Matcher year = java.util.regex.Pattern.compile("\\d{4}(-\\d{2,4})?").matcher(old);
                    gone.stale = year.find() ? competition + " " + year.group() : old;
                    return gone;
                }
                Table t = readEspnTable(json);
                t.league = l[1];
                brazilianZones(l[1], t);
                keepDivision(competition, t);
                if (nationsLeague(competition)) {
                    for (List<Standing> group : t.groups) for (Standing row : group) row.team = shown(competition, row.team);
                }
                return t;
            }
        }
        for (String[] l : TABLE_LEAGUES_DB) {
            if (!competition.contains(l[0])) continue;
            Calendar now = Calendar.getInstance(BRASILIA);
            int y = now.get(Calendar.YEAR);
            String season = now.get(Calendar.MONTH) >= Calendar.JULY ? y + "-" + (y + 1) : (y - 1) + "-" + y;
            Table official = readDbTable(get(DB + "lookuptable.php?l=" + l[1] + "&s=" + season));
            if (!l[1].equals(CZECH_ID)) return official;
            try {
                return czechTable(season, official);
            } catch (IOException | org.json.JSONException e) {
                AppLog.w("football czech table: " + e.getMessage());
                return official;        // a round not read yet (too many requests): the next fetch goes on from the ones kept
            }
        }
        return null;
    }

    /**
     * The Czech table from the season's results: the free key's table stops at the top five. Every game ended so far counts
     * (points, then goal difference, then goals scored; the league's own head-to-head rule may order a tie otherwise). The
     * zones stay where TheSportsDB's table puts them, by position.
     */
    private static Table czechTable(String season, Table official) throws IOException, org.json.JSONException {
        int last = 0;
        for (Ev e : readDbEvents(DB + "eventspastleague.php?id=" + CZECH_ID, CZECH)) if (season.equals(e.season)) last = Math.max(last, e.round);
        if (last == 0) return official;
        Map<String, Standing> clubs = new java.util.LinkedHashMap<>();
        for (int r = 1; r <= last; r++) {
            for (Ev e : czechRound(season, r)) {
                Standing home = clubs.get(e.homeName), away = clubs.get(e.awayName);
                if (home == null) clubs.put(e.homeName, home = club(e.homeName, e.homeLogo));
                if (away == null) clubs.put(e.awayName, away = club(e.awayName, e.awayLogo));
                if (e.state != FINISHED || e.homeScore < 0 || e.awayScore < 0) continue;
                result(home, e.homeScore, e.awayScore);
                result(away, e.awayScore, e.homeScore);
            }
        }
        if (clubs.size() <= (official.groups.isEmpty() ? 0 : official.groups.get(0).size())) return official;
        List<Standing> list = new ArrayList<>(clubs.values());
        Collections.sort(list, new Comparator<Standing>() {
            @Override public int compare(Standing a, Standing b) {
                if (a.points != b.points) return Integer.compare(b.points, a.points);
                if (a.diff != b.diff) return Integer.compare(b.diff, a.diff);
                if (a.goalsFor != b.goalsFor) return Integer.compare(b.goalsFor, a.goalsFor);
                return a.team.compareTo(b.team);
            }
        });
        List<Standing> marks = official.groups.isEmpty() ? new ArrayList<Standing>() : official.groups.get(0);
        for (int i = 0; i < list.size(); i++) {
            list.get(i).rank = i + 1;
            if (i < marks.size()) {
                list.get(i).zone = marks.get(i).zone;
                list.get(i).color = marks.get(i).color;
            }
        }
        Table t = new Table();
        t.at = System.currentTimeMillis();
        t.names.add("");
        t.groups.add(list);
        return t;
    }

    private static Standing club(String name, String logo) {
        Standing s = new Standing();
        s.team = name;
        s.logo = logo.endsWith("/small") ? logo.substring(0, logo.length() - 6) + "/tiny" : logo;
        return s;
    }

    /** One ended game on a club's line. */
    private static void result(Standing s, int goalsFor, int goalsAgainst) {
        s.played++;
        s.goalsFor += goalsFor;
        s.goalsAgainst += goalsAgainst;
        s.diff = s.goalsFor - s.goalsAgainst;
        if (goalsFor > goalsAgainst) s.win++; else if (goalsFor == goalsAgainst) s.draw++; else s.loss++;
        s.points = s.win * 3 + s.draw;
    }

    /** "UEFA Nations League - B": only the groups of that division ("Grupo B1"...). The plain name keeps them all. */
    private static void keepDivision(String competition, Table t) {
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("Nations League - ([A-D])$").matcher(competition);
        if (!m.find()) return;
        String prefix = "Grupo " + m.group(1);
        for (int i = t.names.size() - 1; i >= 0; i--) {
            if (t.names.get(i).startsWith(prefix)) continue;
            t.names.remove(i);
            t.groups.remove(i);
        }
    }

    /**
     * The name of the edition when ESPN's standings are not of the one being played now, else null. A season that crosses
     * the new year ("2026-27 …") started this year from July on and last year before it; one named by a single year is this
     * year's. So the table of Euro 2024 or of the 2025 Africa Cup is not shown in 2026 as if it were current.
     */
    private static String olderEdition(String json) {
        try {
            JSONArray children = new JSONObject(json).optJSONArray("children");
            if (children == null || children.length() == 0) return null;
            JSONObject standings = children.getJSONObject(0).optJSONObject("standings");
            if (standings == null) return null;
            int season = standings.optInt("season", 0);
            String name = standings.optString("seasonDisplayName", "");
            if (season == 0) return null;
            Calendar now = Calendar.getInstance(BRASILIA);
            int y = now.get(Calendar.YEAR);
            boolean crosses = name.matches("^[0-9]{4}-[0-9]{2}.*");
            int expected = crosses ? (now.get(Calendar.MONTH) >= Calendar.JULY ? y : y - 1) : y;
            return season == expected ? null : (name.isEmpty() ? String.valueOf(season) : name);
        } catch (org.json.JSONException e) {
            return null;
        }
    }

    private static Table readEspnTable(String json) throws org.json.JSONException {
        Table table = new Table();
        table.at = System.currentTimeMillis();
        JSONArray children = new JSONObject(json).optJSONArray("children");
        if (children == null) return table;
        for (int i = 0; i < children.length(); i++) {
            JSONObject child = children.getJSONObject(i);
            JSONArray entries = child.getJSONObject("standings").optJSONArray("entries");
            if (entries == null || entries.length() == 0) continue;
            List<Standing> list = new ArrayList<>();
            for (int j = 0; j < entries.length(); j++) {
                JSONObject e = entries.getJSONObject(j);
                JSONObject team = e.getJSONObject("team");
                Standing s = new Standing();
                s.id = team.optString("id");
                s.team = team.optString("shortDisplayName", team.optString("displayName"));
                if (s.team.isEmpty()) s.team = team.optString("displayName");
                JSONArray logos = team.optJSONArray("logos");
                if (logos != null && logos.length() > 0) s.logo = logos.getJSONObject(0).optString("href", "");
                JSONArray stats = e.optJSONArray("stats");
                for (int n = 0; stats != null && n < stats.length(); n++) {
                    JSONObject st = stats.getJSONObject(n);
                    int v = (int) Math.round(st.optDouble("value", 0));
                    switch (st.optString("name")) {
                        case "rank": s.rank = v; break;
                        case "gamesPlayed": s.played = v; break;
                        case "wins": s.win = v; break;
                        case "ties": s.draw = v; break;
                        case "losses": s.loss = v; break;
                        case "pointsFor": s.goalsFor = v; break;
                        case "pointsAgainst": s.goalsAgainst = v; break;
                        case "pointDifferential": s.diff = v; break;
                        case "points": s.points = v; break;
                        default: break;
                    }
                }
                JSONObject note = e.optJSONObject("note");
                if (note != null) {
                    s.zone = zoneName(note.optString("description", ""));
                    try {
                        s.color = vivid(0xFF000000 | Integer.parseInt(note.optString("color", "#808080").replace("#", ""), 16));
                    } catch (NumberFormatException ignored) {
                        s.color = 0xFF808080;
                    }
                }
                int fixed = zoneColor(s.zone);
                if (fixed != 0) s.color = fixed;
                if (s.rank == 0) s.rank = j + 1;
                list.add(s);
            }
            Collections.sort(list, new Comparator<Standing>() {
                @Override public int compare(Standing a, Standing b) { return Integer.compare(a.rank, b.rank); }
            });
            table.names.add(children.length() > 1 ? groupName(child.optString("name", "")) : "");
            table.groups.add(list);
        }
        return table;
    }

    /**
     * One color per kind of zone, the same in every league (ESPN's own differ from league to league: the Europa League green in
     * one, blue in another, and two zones of a table often share one); 0 for a zone not listed, which keeps ESPN's.
     */
    private static int zoneColor(String zone) {
        switch (zone) {
            case "Champions League": case "Libertadores": case "Oitavas de final": case "Acesso": case "Fase final":
            case "Playoff (1ª rodada)": case "Classificado": return Z_CL;
            case "Pré-Champions": case "Pré-Libertadores": case "Playoff (cabeça de chave)": case "Playoff de acesso": return Z_PRECL;
            case "Europa League": return Z_EL;
            case "Pré-Europa League": return Z_PREEL;
            case "Conference League": case "Sul-Americana": case "Playoff Sul-Americana": case "Playoff": case "Playoff (wild card)": return Z_CONF;
            case "Pré-Conference": return Z_PRECONF;
            case "Playoff de mata-mata": case "Playoff de rebaixamento": case "Playoff europeu": return Z_PLAYOFF;
            case "Rebaixamento": case "Eliminado": return Z_REL;
            default: return 0;
        }
    }

    /** The zone's color made bright and saturated (ESPN's are pastel); greys stay grey. */
    private static int vivid(int color) {
        float[] hsv = new float[3];
        android.graphics.Color.colorToHSV(color, hsv);
        if (hsv[1] < 0.12f) return color;
        hsv[1] = Math.max(hsv[1], 0.9f);
        hsv[2] = 1f;
        return android.graphics.Color.HSVToColor(0xFF, hsv);
    }

    private static Table readDbTable(String json) throws org.json.JSONException {
        Table table = new Table();
        table.at = System.currentTimeMillis();
        JSONArray rows = new JSONObject(json).optJSONArray("table");
        if (rows == null) return table;
        List<Standing> list = new ArrayList<>();
        for (int i = 0; i < rows.length(); i++) {
            JSONObject r = rows.getJSONObject(i);
            Standing s = new Standing();
            s.rank = r.optInt("intRank", i + 1);
            s.team = r.optString("strTeam");
            s.logo = r.optString("strBadge");
            s.played = r.optInt("intPlayed");
            s.win = r.optInt("intWin");
            s.draw = r.optInt("intDraw");
            s.loss = r.optInt("intLoss");
            s.goalsFor = r.optInt("intGoalsFor");
            s.goalsAgainst = r.optInt("intGoalsAgainst");
            s.diff = r.optInt("intGoalDifference");
            s.points = r.optInt("intPoints");
            s.zone = zoneName(r.optString("strDescription", ""));
            if (!s.zone.isEmpty()) s.color = s.zone.contains("Rebaix") ? Z_REL : s.zone.contains("Playoff") ? Z_PLAYOFF : Z_CL;
            list.add(s);
        }
        Collections.sort(list, new Comparator<Standing>() {
            @Override public int compare(Standing a, Standing b) { return Integer.compare(a.rank, b.rank); }
        });
        table.names.add("");
        table.groups.add(list);
        return table;
    }

    // Vivid marks (a thick bar beside the club): green for the top, red for the drop, and a clear color for each step between
    private static final int Z_CL = 0xFF00C853, Z_PRECL = 0xFF69F0AE, Z_EL = 0xFFFF9100, Z_PREEL = 0xFFFFB74D, Z_CONF = 0xFF2979FF,
            Z_PRECONF = 0xFF82B1FF, Z_PLAYOFF = 0xFFFFD600, Z_REL = 0xFFFF1744;

    /**
     * The zones of the leagues whose ESPN notes are missing or wrong, by position (the same rules every season): {from, to, zone, color};
     * a negative position counts from the bottom (-3 = the last three).
     */
    private static Object[][] zoneRules(String league) {
        switch (league) {
            case "bra.1": return new Object[][] {{1, 4, "Libertadores", Z_CL}, {5, 6, "Pré-Libertadores", Z_PRECL}, {7, 12, "Sul-Americana", Z_CONF},
                    {-4, -1, "Rebaixamento", Z_REL}};
            // From 2026 the Série B has playoffs: the top two go up, 3rd to 6th play for the other two places
            case "bra.2": return new Object[][] {{1, 2, "Acesso", Z_CL}, {3, 6, "Playoff de acesso", Z_PLAYOFF}, {-4, -1, "Rebaixamento", Z_REL}};
            case "fra.1": return new Object[][] {{1, 3, "Champions League", Z_CL}, {4, 4, "Pré-Champions", Z_PRECL}, {5, 5, "Europa League", Z_EL},
                    {6, 6, "Pré-Conference", Z_PRECONF}, {16, 16, "Playoff de rebaixamento", Z_PLAYOFF}, {-2, -1, "Rebaixamento", Z_REL}};
            case "ned.1": return new Object[][] {{1, 1, "Champions League", Z_CL}, {2, 2, "Pré-Champions", Z_PRECL}, {3, 3, "Pré-Europa League", Z_PREEL},
                    {4, 4, "Pré-Conference", Z_PRECONF}, {16, 16, "Playoff de rebaixamento", Z_PLAYOFF}, {-2, -1, "Rebaixamento", Z_REL}};
            case "esp.1": return new Object[][] {{1, 4, "Champions League", Z_CL}, {5, 6, "Europa League", Z_EL}, {7, 7, "Pré-Conference", Z_PRECONF},
                    {-3, -1, "Rebaixamento", Z_REL}};
            default: return null;
        }
    }

    private static void brazilianZones(String league, Table t) {
        Object[][] rules = zoneRules(league);
        if (rules == null || t.groups.size() != 1) return;
        List<Standing> list = t.groups.get(0);
        for (Standing s : list) {
            s.zone = "";
            s.color = 0;
            for (Object[] r : rules) {
                int from = (Integer) r[0] < 0 ? list.size() + (Integer) r[0] + 1 : (Integer) r[0];
                int to = (Integer) r[1] < 0 ? list.size() + (Integer) r[1] + 1 : (Integer) r[1];
                if (s.rank >= from && s.rank <= to) mark(s, (String) r[2], (Integer) r[3]);
            }
        }
    }

    private static void mark(Standing s, String zone, int color) {
        s.zone = zone;
        s.color = color;
    }

    private static String zoneName(String english) {
        for (String[] z : ZONES) if (english.contains(z[0])) return z[1];
        return english;
    }

    private static String groupName(String english) {
        String s = english.replace("Eastern Conference", "Conferência Leste").replace("Western Conference", "Conferência Oeste")
                .replace("East Region", "Região Leste").replace("West Region", "Região Oeste")
                .replace("Group ", "Grupo ").replace("Apertura", "Apertura").replace("Clausura", "Clausura");
        return s;
    }

    // MARK: - Cup brackets (ESPN's whole-year scoreboard of the cup, by round)

    /** One tie of a knockout: two clubs, one or two legs. `winner` is 0 until it is decided (1 = the first club, 2 = the second). */
    static final class Tie {
        String teamA = "", teamB = "", logoA = "", logoB = "";
        int aggA = -1, aggB = -1, winner;
        final List<Leg> games = new ArrayList<>();     // each game of the tie, for the bracket's two halves
        String pens = "";      // the penalty shootout, when there was one: "Pênaltis: A 3 x 1 B"
        boolean live;
        long start;
        final List<String> legs = new ArrayList<>();     // "Ida: A 1 x 1 B", "Volta: qua. 19h30"
    }

    /** One game of a tie: who was at home, the score and (when it went there) the penalties; -1 where unknown. */
    static final class Leg {
        String home = "", away = "", logoH = "", logoA = "", when = "";
        int hs = -1, as = -1, penH = -1, penA = -1;
        boolean live, played;
    }

    /** A cup's rounds, earliest first, each with its ties. */
    static final class Bracket {
        final List<String> names = new ArrayList<>();
        final List<List<Tie>> rounds = new ArrayList<>();
        int current;       // the round to open on: the first one not finished
        long at;
    }

    private static final String[][] CUP_LEAGUES = {
        {"Copa do Brasil", "bra.copa_do_brazil"}, {"Copa do Rei", "esp.copa_del_rey"}, {"Copa da Alemanha", "ger.dfb_pokal"}, {"Copa Itália", "ita.coppa_italia"},
        {"Champions League", "uefa.champions"}, {"Europa League", "uefa.europa"}, {"Conference League", "uefa.europa.conf"},
        {"Libertadores", "conmebol.libertadores"}, {"Sul-Americana", "conmebol.sudamericana"},
        {"Eurocopa", "uefa.euro"}, {"Copa América", "conmebol.america"}, {"Copa Africana", "caf.nations"},
        {"Copa da Inglaterra", "eng.fa"}, {"Copa da Liga Inglesa", "eng.league_cup"}, {"Copa Argentina", "arg.copa"},
        {"Mexicano", "mex.1"},      // a league with a table, then the Liguilla (quarterfinals to the final) of each Apertura and Clausura
        {"Argentino", "arg.1"},     // a league with a table, then the playoffs of each Apertura and Clausura
        {"MLS", "usa.1"},           // a league with a table, then the conferences' playoffs and the MLS Cup
        {"Neerlandês", "ned.1"},    // a league with a table, then the playoffs for Europe's Conference League
        {"Uruguaio", "uru.1"},      // a league with a table, then the championship playoffs
        {"Carioca", "bra.camp.carioca"},
        {"Paulista", "bra.camp.paulista"},
        {"UEFA Nations League - A", "uefa.nations"},
    };

    /** ESPN's round slugs in the order they are played, with their names. A slug not here goes by its first game's date. */
    private static final String[][] ROUNDS = {
        {"round-of-128", "64 avos de final"}, {"first-round", "Primeira fase"}, {"second-round", "Segunda fase"},
        {"third-round", "Terceira fase"}, {"fourth-round", "Quarta fase"}, {"fifth-round", "Quinta fase"},
        {"sixth-round", "Sexta fase"}, {"round-of-64", "32 avos de final"}, {"round-of-32", "16 avos de final"},
        {"wild-card", "Wild card"}, {"round-one", "Primeira rodada"}, {"intermedio-final", "Final intermediária"},
        {"relegation-playoffs", "Playoffs de rebaixamento"}, {"championship-playoff-semifinal", "Semifinais do campeonato"},
        {"championship-playoff-finals", "Final do campeonato"},
        {"knockout-round-playoffs", "Playoffs"}, {"round-of-16", "Oitavas de final"}, {"quarterfinals", "Quartas de final"}, {"semifinals", "Semifinais"},
        {"third-place", "Disputa do 3º lugar"}, {"final", "Final"}, {"finals", "Final"}, {"mls-cup", "Final da MLS"},
    };

    private final Map<String, Bracket> brackets = new HashMap<>();

    /** Whether a knockout cup has a bracket to show (the leagues with a table show that instead). */
    static boolean hasBracket(String competition) {
        if (womenOrYouth(competition)) return false;
        if (serieB(competition)) return true;
        for (String[] l : CUP_LEAGUES) if (competition.contains(l[0])) return true;
        return false;
    }

    /** The Série B: a league with a table, then (from 2026) a promotion playoff between 3rd and 6th, shown as a bracket. */
    static boolean serieB(String competition) {
        return competition.contains("Série B") && !competition.contains("(");
    }

    /**
     * The Série B's promotion playoff. ESPN files its games as ordinary league games (no round, no note), so a playoff game
     * is one between two clubs that have both played their 38 rounds already. Two legs each; a tie that brings two winners
     * together later goes in a second round. A level aggregate goes to the club with the better campaign, which plays the
     * second leg at home.
     */
    private Bracket serieBPlayoff() throws IOException, org.json.JSONException {
        Bracket out = new Bracket();
        out.at = System.currentTimeMillis();
        JSONArray all = new JSONArray();
        addEvents(all, get(LEAGUE_SCORES + "bra.2/scoreboard?limit=1000&dates=" + Calendar.getInstance(BRASILIA).get(Calendar.YEAR)));
        List<JSONObject> games = new ArrayList<>();
        for (int i = 0; i < all.length(); i++) games.add(all.getJSONObject(i));
        Collections.sort(games, new Comparator<JSONObject>() {
            @Override public int compare(JSONObject a, JSONObject b) { return a.optString("date", "").compareTo(b.optString("date", "")); }
        });
        Map<String, Integer> played = new HashMap<>();
        List<JSONObject> playoff = new ArrayList<>();
        for (JSONObject e : games) {
            JSONArray cs = e.getJSONArray("competitions").getJSONObject(0).getJSONArray("competitors");
            if (cs.length() != 2) continue;
            String a = cs.getJSONObject(0).getJSONObject("team").optString("id"), b = cs.getJSONObject(1).getJSONObject("team").optString("id");
            String na = cs.getJSONObject(0).getJSONObject("team").optString("displayName"), nb = cs.getJSONObject(1).getJSONObject("team").optString("displayName");
            if (a.isEmpty() || b.isEmpty() || na.startsWith("TBD") || nb.startsWith("TBD")) continue;      // a game whose clubs aren't known yet
            int pa = played.containsKey(a) ? played.get(a) : 0, pb = played.containsKey(b) ? played.get(b) : 0;
            if (pa >= 38 && pb >= 38) {
                playoff.add(e);
            } else {
                played.put(a, pa + 1);
                played.put(b, pb + 1);
            }
        }
        if (playoff.isEmpty()) return out;
        List<Tie> first = new ArrayList<>(), second = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (Tie t : buildTies(playoff)) {
            boolean later = seen.contains(t.teamA) || seen.contains(t.teamB);
            seen.add(t.teamA);
            seen.add(t.teamB);
            if (t.winner == 0 && !t.live && t.aggA >= 0 && t.aggA == t.aggB && t.games.size() >= 2) {
                boolean allPlayed = true;
                for (Leg g : t.games) if (!g.played) allPlayed = false;
                if (allPlayed) {
                    String host = t.games.get(t.games.size() - 1).home;
                    t.winner = host.equals(t.teamA) ? 1 : 2;
                    t.pens = "Empate no placar somado: avança a melhor campanha";
                }
            }
            (later ? second : first).add(t);
        }
        out.names.add("Playoff de acesso");
        out.rounds.add(first);
        if (!second.isEmpty()) {
            out.names.add("Final do playoff");
            out.rounds.add(second);
        }
        out.current = 0;
        for (int r = 0; r < out.rounds.size(); r++) {
            boolean open = false;
            for (Tie t : out.rounds.get(r)) if (t.winner == 0) open = true;
            if (open) {
                out.current = r;
                break;
            }
            out.current = r;
        }
        return out;
    }

    Bracket bracket(String competition) {
        synchronized (brackets) {
            return brackets.get(competition);
        }
    }

    void loadBracket(final String competition, final Runnable done) {
        TABLE_LOADER.execute(new Runnable() {
            @Override public void run() {
                try {
                    if (serieB(competition)) {
                        Bracket b = serieBPlayoff();
                        synchronized (brackets) {
                            brackets.put(competition, b);
                        }
                    }
                    for (String[] l : CUP_LEAGUES) {
                        if (serieB(competition) || !competition.contains(l[0])) continue;
                        // ESPN answers by calendar year, and a season that crosses the new year is split in two: this year's
                        // answer holds the end of last season (its knockout) beside the start of this one. So this year and the
                        // next are read together (a knockout dated early next year), and readBracket keeps one season only.
                        int y = Calendar.getInstance(BRASILIA).get(Calendar.YEAR);
                        String base = LEAGUE_SCORES + l[1] + "/scoreboard?limit=1000&dates=";
                        JSONArray all = new JSONArray();
                        addEvents(all, get(base + y));
                        try {
                            addEvents(all, get(base + (y + 1)));
                        } catch (IOException | org.json.JSONException ignored) {
                            // next year's games are not out yet
                        }
                        if (!anyStarted(all)) addEvents(all, get(base + (y - 1)));      // a new calendar-year season that has not begun
                        Bracket b = readBracket(all);
                        synchronized (brackets) {
                            brackets.put(competition, b);      // no knockout this season (yet): an empty bracket says so
                        }
                        break;
                    }
                } catch (IOException | org.json.JSONException e) {
                    AppLog.w("football bracket " + competition + ": " + e.getMessage());
                }
                if (done != null) main.post(done);
            }
        });
    }

    private static void addEvents(JSONArray into, String json) throws org.json.JSONException {
        JSONArray events = new JSONObject(json).optJSONArray("events");
        for (int i = 0; events != null && i < events.length(); i++) into.put(events.getJSONObject(i));
    }

    private static boolean anyStarted(JSONArray events) {
        long now = System.currentTimeMillis();
        for (int i = 0; i < events.length(); i++) {
            JSONObject e = events.optJSONObject(i);
            if (e != null && parseUtc(e.optString("date", "")) <= now) return true;
        }
        return false;
    }

    private static Bracket readBracket(JSONArray events) throws org.json.JSONException {
        Bracket out = new Bracket();
        out.at = System.currentTimeMillis();
        // The season being played, by the same rule as the tables: one that starts in the second half of the year (Aug to Dec)
        // crosses the new year, so it is the current one from July on and until next June; one that starts earlier is a
        // calendar-year season. An older season's knockout, dated in this year's first months, is not this one's, and with no
        // season in play (Euro 2024, say) there is no bracket.
        Calendar nowCal = Calendar.getInstance(BRASILIA);
        int y = nowCal.get(Calendar.YEAR);
        Map<Integer, Long> started = new HashMap<>();
        for (int i = 0; i < events.length(); i++) {
            JSONObject e = events.getJSONObject(i);
            int sy = e.getJSONObject("season").optInt("year", 0);
            long at = parseUtc(e.optString("date", ""));
            Long old = started.get(sy);
            if (old == null || at < old) started.put(sy, at);
        }
        int season = -1;
        for (Map.Entry<Integer, Long> s : started.entrySet()) {
            Calendar first = Calendar.getInstance(BRASILIA);
            first.setTimeInMillis(s.getValue());
            boolean crosses = first.get(Calendar.MONTH) >= Calendar.JULY;
            int expected = crosses ? (nowCal.get(Calendar.MONTH) >= Calendar.JULY ? y : y - 1) : y;
            if (s.getKey() == expected) season = s.getKey();
        }
        if (season < 0) return out;
        // The games by round, then by tie (the same two clubs in the round)
        Map<String, List<JSONObject>> byRound = new HashMap<>();
        Map<String, Long> firstDate = new HashMap<>();
        for (int i = 0; i < events.length(); i++) {
            JSONObject e = events.getJSONObject(i);
            if (e.getJSONObject("season").optInt("year", 0) != season) continue;
            String slug = e.getJSONObject("season").optString("slug", "");
            if (slug.isEmpty() || slug.contains("league-phase") || slug.contains("group") || slug.endsWith("-stage") || slug.equals("regular-season")) continue;     // only the knockout
            if (!byRound.containsKey(slug)) byRound.put(slug, new ArrayList<JSONObject>());
            byRound.get(slug).add(e);
            long at = parseUtc(e.optString("date", ""));
            Long old = firstDate.get(slug);
            if (old == null || at < old) firstDate.put(slug, at);
        }
        // Liga MX: two tournaments a season, each a league ("torneo-apertura") and then its knockout ("apertura---quarterfinals").
        // Only the knockout of the tournament being played (the last league to start) is this one's.
        String torneo = null;
        for (String slug : new ArrayList<>(byRound.keySet())) {
            if (!slug.startsWith("torneo-")) continue;
            if (torneo == null || firstDate.get(slug) > firstDate.get("torneo-" + torneo)) torneo = slug.substring(7);
            byRound.remove(slug);
        }
        for (String slug : new ArrayList<>(byRound.keySet())) {
            int cut = slug.indexOf("---");
            if (torneo != null && cut > 0 && !slug.substring(0, cut).equals(torneo)) byRound.remove(slug);
        }
        // Carioca: the Taça Guanabara, then the Taça Rio, each with its own knockout: only the one that started last is shown
        Map<String, Long> tacaStart = new HashMap<>();
        for (String slug : byRound.keySet()) {
            if (!slug.startsWith("taca-")) continue;
            int cut = slug.indexOf("---");
            String name = cut > 0 ? slug.substring(0, cut) : slug;
            Long old = tacaStart.get(name);
            if (old == null || firstDate.get(slug) < old) tacaStart.put(name, firstDate.get(slug));
        }
        String taca = null;
        for (Map.Entry<String, Long> t : tacaStart.entrySet()) {
            if (taca == null || t.getValue() > tacaStart.get(taca)) taca = t.getKey();
        }
        for (String slug : new ArrayList<>(byRound.keySet())) {
            if (taca != null && slug.startsWith("taca-") && !slug.equals(taca) && !slug.startsWith(taca + "---")) byRound.remove(slug);
        }
        List<String> slugs = new ArrayList<>(byRound.keySet());
        final Map<String, Long> first = firstDate;
        Collections.sort(slugs, new Comparator<String>() {
            @Override public int compare(String a, String b) {
                int ia = roundIndex(a), ib = roundIndex(b);
                if (ia >= 0 && ib >= 0) return Integer.compare(ia, ib);
                return Long.compare(first.get(a), first.get(b));
            }
        });
        for (String slug : slugs) {
            List<Tie> ties = buildTies(byRound.get(slug));
            if (ties.isEmpty()) continue;
            out.names.add(roundName(slug));
            out.rounds.add(ties);
        }
        // Opens on the first round that still has a game to play (or the last one)
        out.current = Math.max(0, out.rounds.size() - 1);
        for (int r = 0; r < out.rounds.size(); r++) {
            boolean open = false;
            for (Tie t : out.rounds.get(r)) if (t.winner == 0) open = true;
            if (open) {
                out.current = r;
                break;
            }
        }
        return out;
    }

    private static int roundIndex(String slug) {
        int cut = slug.indexOf("---");      // "apertura---quarterfinals": the round after the tournament's name
        if (cut >= 0) slug = slug.substring(cut + 3);
        for (int i = 0; i < ROUNDS.length; i++) if (ROUNDS[i][0].equals(slug)) return i;
        return -1;
    }

    private static String roundName(String slug) {
        int i = roundIndex(slug);
        return i >= 0 ? ROUNDS[i][1] : slug.replace('-', ' ');
    }

    private static List<Tie> buildTies(List<JSONObject> games) throws org.json.JSONException {
        Collections.sort(games, new Comparator<JSONObject>() {
            @Override public int compare(JSONObject a, JSONObject b) { return a.optString("date", "").compareTo(b.optString("date", "")); }
        });
        Map<String, Tie> ties = new java.util.LinkedHashMap<>();
        Map<String, String> idA = new HashMap<>();
        SimpleDateFormat when = new SimpleDateFormat("EEE dd/MM HH'h'mm", new Locale("pt", "BR"));
        when.setTimeZone(BRASILIA);
        for (JSONObject e : games) {
            JSONObject comp = e.getJSONArray("competitions").getJSONObject(0);
            JSONArray cs = comp.getJSONArray("competitors");
            JSONObject home = null, away = null;
            for (int i = 0; i < cs.length(); i++) {
                JSONObject c = cs.getJSONObject(i);
                if ("home".equals(c.optString("homeAway"))) home = c; else away = c;
            }
            if (home == null || away == null) continue;
            JSONObject ht = home.getJSONObject("team"), at = away.getJSONObject("team");
            String hid = ht.optString("id"), aid = at.optString("id");
            String key = hid.compareTo(aid) < 0 ? hid + "|" + aid : aid + "|" + hid;
            Tie t = ties.get(key);
            if (t == null) {      // the first club is the home side of the first leg
                t = new Tie();
                t.teamA = ht.optString("displayName");
                t.teamB = at.optString("displayName");
                t.logoA = ht.optString("logo");
                t.logoB = at.optString("logo");
                t.start = parseUtc(e.optString("date", ""));
                ties.put(key, t);
                idA.put(key, hid);
            }
            boolean aIsHome = hid.equals(idA.get(key));
            JSONObject status = e.optJSONObject("status");
            String state = status == null || status.optJSONObject("type") == null ? "" : status.getJSONObject("type").optString("state");
            long start = parseUtc(e.optString("date", ""));
            int hs = home.optInt("score", -1), as = away.optInt("score", -1);
            if (home.optString("score", "").isEmpty()) hs = -1;
            if (away.optString("score", "").isEmpty()) as = -1;
            JSONArray notes = comp.optJSONArray("notes");
            String note = notes != null && notes.length() > 0 ? notes.getJSONObject(0).optString("text", "") : "";
            Leg lg = new Leg();
            lg.home = ht.optString("displayName");
            lg.away = at.optString("displayName");
            lg.logoH = ht.optString("logo");
            lg.logoA = at.optString("logo");
            lg.when = when.format(start);
            lg.live = state.equals("in");
            lg.played = state.equals("post") || state.equals("in");
            if (lg.played) {
                lg.hs = hs;
                lg.as = as;
            }
            t.games.add(lg);
            String leg;
            if (state.equals("post") || state.equals("in")) {
                String score = (aIsHome ? t.teamA : t.teamB) + " " + hs + " x " + as + " " + (aIsHome ? t.teamB : t.teamA);
                leg = score + (state.equals("in") ? "  (ao vivo)" : "");
                if (state.equals("in")) t.live = true;
                if (hs >= 0 && as >= 0) {
                    t.aggA = Math.max(0, t.aggA) + (aIsHome ? hs : as);
                    t.aggB = Math.max(0, t.aggB) + (aIsHome ? as : hs);
                }
                if (state.equals("post") && (home.has("shootoutScore") || away.has("shootoutScore"))) {      // decided on penalties
                    int ph = home.optInt("shootoutScore", -1), pa = away.optInt("shootoutScore", -1);
                    lg.penH = ph;
                    lg.penA = pa;
                    boolean homeWon = home.optBoolean("winner", ph > pa);
                    boolean winnerIsA = homeWon == aIsHome;
                    t.winner = winnerIsA ? 1 : 2;
                    t.pens = "Pênaltis";
                }
                // "Toluca win 4-2 on aggregate" (Liga MX), "Pachuca advance ..." (a level aggregate or penalties)
                if (note.contains(" win ") && note.contains("aggregate") && state.equals("post")) {
                    String who = note.substring(0, note.indexOf(" win "));
                    if (who.contains(" - ")) who = who.substring(who.lastIndexOf(" - ") + 3);
                    t.winner = sameClub(who.trim(), t.teamA) ? 1 : sameClub(who.trim(), t.teamB) ? 2 : t.winner;
                }
                if (note.contains(" advance") && state.equals("post")) {
                    String who = note.substring(0, note.indexOf(" advance")).trim();
                    if (who.contains(" - ")) who = who.substring(who.lastIndexOf(" - ") + 3).trim();
                    t.winner = sameClub(who, t.teamA) ? 1 : sameClub(who, t.teamB) ? 2 : t.winner;
                    java.util.regex.Matcher m = java.util.regex.Pattern.compile("([0-9]+)-([0-9]+) on penalties").matcher(note);
                    if (m.find() && t.winner != 0) {      // the note gives the winner's penalties first
                        String w = m.group(1), l = m.group(2);
                        boolean winnerHome = sameClub(who, lg.home);
                        lg.penH = Integer.parseInt(winnerHome ? w : l);
                        lg.penA = Integer.parseInt(winnerHome ? l : w);
                        t.pens = "Pênaltis: " + t.teamA + " " + (t.winner == 1 ? w : l) + " x " + (t.winner == 1 ? l : w) + " " + t.teamB;
                    }
                }
            } else {
                leg = when.format(start);
            }
            t.legs.add(leg);
        }
        List<Tie> out = new ArrayList<>(ties.values());
        for (Tie t : out) {      // two games: "Ida" and "Volta" in front of each
            if (t.legs.size() < 2) continue;
            for (int i = 0; i < t.legs.size(); i++) t.legs.set(i, (i == 0 ? "Ida: " : "Volta: ") + t.legs.get(i));
        }
        for (Tie t : out) {
            // An unfinished tie has no winner; a finished one goes to the club with more goals overall (penalties decided it otherwise)
            if (t.winner == 0 && !t.live && t.aggA >= 0 && t.aggA != t.aggB) {
                boolean allPlayed = true;
                for (String l : t.legs) if (!l.contains(" x ")) allPlayed = false;
                if (allPlayed) t.winner = t.aggA > t.aggB ? 1 : 2;
            }
        }
        return out;
    }

    /** Whether two spellings are the same club (a table's name and a game's). */
    static boolean sameClub(String a, String b) {
        return similarity(tokens(a), tokens(b)) >= 1.0;
    }

    // MARK: - Which Premiere

    /** mi.tv's page of each Premiere channel, and the name its number has in claro_channels. */
    private static final String[][] PREMIERES = {{"premiere-clubes", "premiere"}, {"premiere-2", "premiere 2"}, {"premiere-3", "premiere 3"},
        {"premiere-4", "premiere 4"}, {"premiere-5", "premiere 5"}, {"premiere-6", "premiere 6"}, {"premiere-7", "premiere 7"}, {"premiere-8", "premiere 8"}};
    private static final java.util.regex.Pattern MITV_ENTRY = java.util.regex.Pattern.compile(
            "<span class=\"time\">(\\d{1,2}):(\\d{2})</span>\\s*<h2>(.*?)</h2>", java.util.regex.Pattern.DOTALL);

    /**
     * Which Premiere channel shows these clubs' game now ("premiere 4"), from mi.tv's schedule of each one; "" when none
     * does within 3 hours of now (the replays later in the day lose to the live game by being further). Blocks: the
     * pages are asked all at once, in about a second.
     */
    static String premiereShowing(final String home, final String away) {
        ExecutorService pool = Executors.newFixedThreadPool(PREMIERES.length);
        List<java.util.concurrent.Future<String>> pages = new ArrayList<>();
        for (final String[] p : PREMIERES) {
            pages.add(pool.submit(new java.util.concurrent.Callable<String>() {
                @Override public String call() throws IOException {
                    return get("https://mi.tv/br/async/channel/" + p[0] + "/-120");      // -120: its times then match the TV guide's
                }
            }));
        }
        pool.shutdown();
        java.util.Calendar now = java.util.Calendar.getInstance(TimeZone.getTimeZone("America/Sao_Paulo"));
        int nowMin = now.get(java.util.Calendar.HOUR_OF_DAY) * 60 + now.get(java.util.Calendar.MINUTE);
        String best = "";
        int bestGap = 181;
        for (int i = 0; i < PREMIERES.length; i++) {
            String page;
            try {
                page = pages.get(i).get(8, java.util.concurrent.TimeUnit.SECONDS);
            } catch (Exception e) {
                continue;
            }
            java.util.regex.Matcher m = MITV_ENTRY.matcher(page);
            while (m.find()) {
                String title = plain(m.group(3).replaceAll("<[^>]*>", " "));
                if (!title.contains(clubWord(home)) || !title.contains(clubWord(away))) continue;
                int at = Integer.parseInt(m.group(1)) * 60 + Integer.parseInt(m.group(2));
                int gap = Math.abs(at - nowMin);
                gap = Math.min(gap, 1440 - gap);
                if (at > nowMin + 30 && gap > 30) gap += 60;      // one starting later counts less than the one on now
                if (gap < bestGap) {
                    bestGap = gap;
                    best = PREMIERES[i][1];
                }
            }
        }
        return best;
    }

    /** A club's longest word, as TV guides also write it ("Atlético-MG" → " atletico "). */
    static String clubWord(String club) {
        String best = "";
        for (String w : plain(club).trim().split(" ")) if (w.length() > best.length()) best = w;
        return " " + best + " ";
    }

    // MARK: - HTTP

    private static String get(String url) throws IOException {
        boolean db = url.startsWith(DB);
        if (db) paceDb();
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(8000);
        c.setReadTimeout(15000);
        // YouTube's results page only carries its video list in the page for a desktop browser.
        boolean youtube = url.startsWith("https://www.youtube.com/");
        c.setRequestProperty("User-Agent", youtube ? "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0 Safari/537.36"
                : "Mozilla/5.0 (Linux; Android; TV) FreeMyTV");
        if (youtube) c.setRequestProperty("Accept-Language", "pt-BR,pt;q=0.9");
        c.setRequestProperty("Accept", "*/*");
        try {
            if (db) dbAnswered(c.getResponseCode());
            if (c.getResponseCode() != 200) throw new IOException("HTTP " + c.getResponseCode());
            try (InputStream in = c.getInputStream()) {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                byte[] buffer = new byte[16384];
                int n;
                while ((n = in.read(buffer)) > 0) out.write(buffer, 0, n);
                return out.toString(StandardCharsets.UTF_8.name());
            }
        } finally {
            c.disconnect();
        }
    }
}
