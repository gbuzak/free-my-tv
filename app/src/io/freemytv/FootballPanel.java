package io.freemytv;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Shader;
import android.text.TextPaint;
import android.text.TextUtils;

import java.text.ParseException;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;

/**
 * The "Futebol" and "Flamengo" tabs of the home screen.
 *  - Futebol: the day's games like Sofascore, grouped into live, upcoming and finished (each group opens and closes with
 *    OK) and, inside each, by competition with its flag. Each game has both crests, the score, the scorers with their
 *    minute and the channel that shows it; OK on a game opens the channel's app on the TV. The first row opens the list
 *    of competitions to show.
 *  - Flamengo: one screen, the next game on top over the club's picture, the games after it and the results under it
 *    (OK: where to watch, or the goals; Left: the years before), and on the right the campaign in the next game's
 *    championship (table, knockout tie or record) and the last five results.
 * HomeView owns the focus zone and the frames; this class draws and handles the moves. Measurements are in the same
 * 1920×1080 space as HomeView (k = width / 1920).
 */
final class FootballPanel {
    interface Host {
        void redraw();
        void toast(String text);
        boolean installed(String pkg);
        boolean open(String pkg, String uri, String label);
        /** Free-to-air TV: the TV's own live TV (tuned to the channel when its number is in config.properties). */
        boolean openLiveTv(String channel);
        /** A pay channel carried by Claro: the Claro box's input (`app` false) or the Claro tv+ app (true). */
        boolean openClaro(String channel, boolean app, String home, String away);
    }

    /** What move() tells HomeView: the focus moved inside the panel, or tried to leave it at the top or the bottom. */
    static final int MOVED = 0, TOP = 1, BOTTOM = 2, STAY = 3;

    private static final int FILTER = 0, HEADER = 1, GAME = 2, NOTE = 3, COMP = 4, CARD = 5, SEARCH = 6, DAY = 7;
    private static final int LIVE_GROUP = 0, NEXT_GROUP = 1, DONE_GROUP = 2, TOMORROW_GROUP = 3, PAST_GROUP = 4, AHEAD_GROUP = 5;
    private static final float COMP_ROW_H = 92, BADGE = 72, DAY_H = 56, SEARCH_W = 84, SEARCH_GAP = 20, MODE_W = 270;   // a competition's row in the games list, and its flag or symbol
    /** The stars of the games playing now in a table: one color per game, none of them the zones' red or green. */
    private static final int[] PAIR_COLORS = {0xFFFF9F0A, 0xFFBF5AF2, 0xFF32ADE6, 0xFFFF2D95, 0xFFFFD60A, 0xFFA2845E};
    private static final float FILTER_H = 56, HEADER_H = 60, GAME_H = 96, NOTE_H = 60, COMP_H = 50, CARD_H = 442;
    private static final float GOAL_LINE = 28, GOAL_MAX = 30, CREST = 64, GAP = 10, WIDTH = 1760, EDGE = 14;
    private static final int RED = 0xFFFF453A, INK = 0xFF1D1D1F, DIM = 0xFF6E6E73, WHITE = 0xFFF5F5F7;
    private static final int PICK_VISIBLE = 6, CAL_VISIBLE = 4;
    private static final String[] WEEKDAYS = {"dom", "seg", "ter", "qua", "qui", "sex", "sáb"};
    private static final String[] MONTHS = {"jan", "fev", "mar", "abr", "mai", "jun", "jul", "ago", "set", "out", "nov", "dez"};

    private static final class Row {
        int type, group;
        String text = "";
        Football.Game game;
        boolean open;
        int count;
        String date = "";
        float top, height;

        boolean linked;     // a competition's title with a table or a bracket behind it (its button on the right opens it)
        int bulk;           // a day's (or group's) title with two or more competitions: 1 "Abrir tudo", 2 "Fechar tudo" on its right

        boolean focusable() {
            return type == FILTER || type == HEADER || type == DAY || type == GAME || type == CARD || type == COMP;
        }
    }

    private final Context context;
    private final Football football;
    private final Host host;
    private final List<Row> rows = new ArrayList<>();
    private final boolean[] collapsed = {false, false, true, false, true, true};   // live, today, finished, tomorrow, the past days, the days ahead
    /** The competitions opened or closed by hand (group + "|" + date + "|" + competition); the rest follow addComp's default. */
    private final java.util.Map<String, Boolean> compOpen = new java.util.HashMap<>();
    private boolean onCompBtn;     // the focus is on the button right of a title: a competition's "Tabela" or "Chaveamento", a day's "Abrir tudo"
    private static final float COMP_BTN_W = 330;
    private final Spring scroll = new Spring(0.32f, 0.92f, 0);
    private final Spring pickScroll = new Spring(0.26f, 0.92f, 0);
    private final Spring calScroll = new Spring(0.28f, 0.92f, 0);
    private final TextPaint fit = new TextPaint();
    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint fadePaint = new Paint(), fadeTopPaint = new Paint();
    private LinearGradient fadeTopShader;
    private float fadeTopAt;
    private LinearGradient fadeShader;
    private float fadeAt;
    private final Paint image = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    private final Path triangle = new Path(), clip = new Path();
    private final RectF box = new RectF(), pickPanel = new RectF(), pickLine = new RectF(), pickCheck = new RectF(), dst = new RectF();
    private Paint strong, name, meta, big, cross, channel, header, comp, title, goalText;
    private float paintsFor;
    private LinearGradient artShader;
    private boolean team;          // the Flamengo tab
    private boolean active;        // the focus is on this panel (else no row looks selected)
    private int focus;
    private float viewH = 520;     // the list's height, in 1920×1080 units

    // Search by club: a keyboard on the left, the club's games (last week to next week) on the right
    private static final int KEY_COLS = 6, KEY_SPACE = 26, KEY_DELETE = 27, KEY_CLEAR = 28, KEY_COUNT = 29, RESULT_MAX = 60;
    private boolean searching, inResults;
    private String query = "";
    private int keyFocus, resultFocus, resultTop;
    private final List<Football.Game> found = new ArrayList<>();
    /** The clubs the typed name matches (Botafogo, Botafogo-PB, Botafogo-SP...): a row of buttons narrows the games to one of them. */
    private final List<String> clubs = new ArrayList<>();
    private String clubFilter = "";        // "" = all the clubs
    private boolean onClubs;                // the focus is on that row
    private int clubFocus;                  // 0 = all, then the clubs
    /** What the results list shows and the focus walks: a String is a year's heading (history search), a Game a result under an open year. */
    private final List<Object> searchLines = new ArrayList<>();
    private final Set<String> openSearchYears = new HashSet<>();
    private boolean yearsTouched;       // the person opened or closed a year: the default (only the latest year open) no longer applies

    // Where to watch, when a game has more than one way
    private boolean choosing;
    private final List<Football.Channel> options = new ArrayList<>();
    private final List<String> optionIcons = new ArrayList<>();      // the app whose icon each way shows (null: none)
    private boolean anyIcon;
    private Football.Game choiceGame;
    private String blockedNote = "";
    private int choiceFocus, choiceTop;

    // A competition's table (OK on its title): fetched on opening, then again while it stays open
    private boolean table;
    private String tableComp = "";
    private int tableFocus, tableTop, tableGroup;
    // OK on a club of a table: its next game in that competition (ESPN's calendar of the club in that league)
    private boolean clubCard;
    private Football.Standing clubRow;
    private String clubLeague = "";
    private boolean roundMode, roundOpened;     // the open window shows the round (Left and Right change it)
    private int roundShown;
    private boolean bracketMode, bracketOpened;    // the open window is a cup's bracket: Left and Right change the round
    private int bracketRound;
    private final android.os.Handler tableTick = new android.os.Handler(android.os.Looper.getMainLooper());
    private final Runnable tableRefresh = new Runnable() {
        @Override public void run() {
            if (!table) return;
            Runnable redraw = new Runnable() {
                @Override public void run() { host.redraw(); }
            };
            if (bracketMode) {
                football.loadBracket(tableComp, redraw);
            } else {
                football.loadTable(tableComp, redraw);
                if (roundMode) football.loadRounds(tableComp, redraw);
            }
            // The Czech table is made once per opening (from many requests to a free source that refuses bursts); the
            // games playing now still move it, from the scores already fetched
            if (!bracketMode && Football.onOpenOnly(tableComp)) return;
            tableTick.postDelayed(this, tableLive() ? 60_000L : 300_000L);
        }
    };

    // Competitions picker
    private boolean picker;
    private final List<String> pickList = new ArrayList<>();
    private final Set<String> pickSet = new HashSet<>();
    private int pickFocus;

    // The Flamengo tab: the next game on top (0), then the games after it and the results, latest first
    private final List<Football.Game> teamSeq = new ArrayList<>();
    private int teamFocus;
    private float teamScroll;      // units the list is scrolled
    private String campaignAsked = "";
    private long campaignAskedAt;      // when that table was last asked for
    // Flamengo's calendar window (the tab is the calendar now; kept for the history's way back)
    private boolean calendar;
    private final List<Football.Game> cal = new ArrayList<>();
    private int calFocus;

    // Flamengo's history window (Left in the calendar): every year since 2008, each opening into its games by championship
    private boolean hist, histSearch;
    private static final int H_YEAR = 0, H_COMP = 1, H_GAME = 2;
    private static final float H_YEAR_H = 72, H_COMP_H = 50, H_GAME_H = 84;

    private static final class HRow {
        int type, year, count;
        String text = "";
        Football.Game game;
        float top, height;
    }

    private final List<HRow> hrows = new ArrayList<>();
    private final Set<Integer> openYears = new HashSet<>();
    private final Spring histScroll = new Spring(0.28f, 0.92f, 0);
    private int hFocus;            // an index into hrows; -1 is the search button
    private float histViewH = 420; // the list's height, in 1920×1080 units

    FootballPanel(Context context, Football football, Host host) {
        this.context = context;
        this.football = football;
        this.host = host;
        byTime = Prefs.footballByTime();
        Crests.listener = host::redraw;
    }

    /** Shows the Futebol (false) or the Flamengo (true) tab. */
    void setTeam(boolean team) {
        if (this.team == team && !rows.isEmpty()) return;
        this.team = team;
        picker = false;
        calendar = false;
        hist = false;
        focus = 0;
        scroll.snap(0);
        rebuild();
    }

    boolean hasFocusable() {
        for (Row r : rows) if (r.focusable()) return true;
        return false;
    }

    // MARK: - Rows

    private static int sideGoals(Football.Game g, boolean home) {
        int n = 0;
        for (Football.Goal goal : g.goals) if (goal.home == home) n++;
        return Math.min(n, (int) GOAL_MAX);
    }

    private static float gameHeight(Football.Game g) {
        int n = Math.max(sideGoals(g, true), sideGoals(g, false));
        return n == 0 ? GAME_H : GAME_H + 10 + n * GOAL_LINE;
    }

    /** Whether the list shows this game: in the picked competitions, or (with "Meus times" on) the ones of the starred clubs. */
    private boolean shows(Football.Game g) {
        if (Football.excluded(g.competition)) return false;
        if (!favsOn) return Football.selected(g.competition);
        String h = Football.plain(g.home), a = Football.plain(g.away);
        for (String f : favs) {
            String p = Football.plain(f);
            if (p.equals(h) || p.equals(a)) return true;
        }
        return false;
    }

    private void toggleFavorite(String club) {
        java.util.Set<String> now = new java.util.LinkedHashSet<>(favs);
        String key = Football.plain(club);
        boolean removed = false;
        for (java.util.Iterator<String> it = now.iterator(); it.hasNext(); ) {
            if (Football.plain(it.next()).equals(key)) {
                it.remove();
                removed = true;
            }
        }
        if (!removed) now.add(club);
        favs = now;
        Prefs.setFavoriteClubs(now);
        host.toast(removed ? club + " saiu dos seus times." : club + " marcado com ★ em Meus times.");
    }

    private boolean isFavorite(String club) {
        String key = Football.plain(club);
        for (String f : favs) if (Football.plain(f).equals(key)) return true;
        return false;
    }

    /** Builds the list again from what Football has (keeps the focus on the same row when it can). */
    void rebuild() {
        favsOn = Prefs.footballFavs();
        favs = Prefs.favoriteClubs();
        Row was = focus >= 0 && focus < rows.size() ? rows.get(focus) : null;
        String wasKey = was == null ? null : was.type + "|" + was.group + "|" + (was.game == null ? was.date + was.text : was.game.date + was.game.time + was.game.home);
        rows.clear();
        if (team) {
            Row r = new Row();
            r.type = CARD;
            r.height = CARD_H;
            rows.add(r);
            focus = 0;
            buildTeam();
            host.redraw();
            return;
        }
        List<Football.Game> live = new ArrayList<>(), next = new ArrayList<>(), done = new ArrayList<>();
        String today = Football.today(), tomorrow = Football.tomorrow();
        List<Football.Game> later = new ArrayList<>(), before = new ArrayList<>(), ahead = new ArrayList<>();
        int shown = 0, total = 0;
        List<Football.Game> all = football.games();
        for (Football.Game g : all) {
            if (g.date.compareTo(today) < 0 && g.status == Football.FINISHED) {    // the last week's results
                if (shows(g)) before.add(g);
                continue;
            }
            if (g.date.compareTo(tomorrow) > 0 && g.status != Football.LIVE) {     // the days after tomorrow
                if (shows(g)) ahead.add(g);
                continue;
            }
            if (g.date.equals(tomorrow) && g.status != Football.LIVE) {
                if (shows(g)) later.add(g);
                continue;
            }
            if (!(g.date.equals(today) || g.status == Football.LIVE)) continue;
            if (g.status == Football.POSTPONED) continue;      // a postponed game isn't today's
            total++;
            if (!shows(g)) continue;
            shown++;
            if (g.status == Football.LIVE) live.add(g);
            else if (g.status == Football.FINISHED) done.add(g);
            else next.add(g);
        }
        java.util.Collections.reverse(done);    // the last result first
        Row f = new Row();
        f.type = FILTER;
        int picked = 0, fresh = 0;
        List<String> comps = football.competitions();
        for (String c : comps) {
            if (Football.selected(c)) picked++;
            if (Football.undecided(c)) fresh++;
        }
        f.text = favsOn ? favs.size() + (favs.size() == 1 ? " time marcado" : " times marcados")
                : picked + " de " + comps.size() + " campeonatos" + (fresh == 0 ? "" : " · " + fresh + (fresh == 1 ? " novo, desligado" : " novos, desligados"));
        rows.add(f);
        addGroup(LIVE_GROUP, "Ao vivo", live);
        addGroup(NEXT_GROUP, "Hoje  " + shortNumbers(today), next);
        addGroup(DONE_GROUP, "Encerrados hoje", done);
        addGroup(TOMORROW_GROUP, "Amanhã  " + shortNumbers(tomorrow), later);
        addDaysGroup(AHEAD_GROUP, "Próximos dias", ahead, false);
        addDaysGroup(PAST_GROUP, "Últimos 7 dias", before, true);
        if (shown == 0) {
            Row n = new Row();
            n.type = NOTE;
            if (all.isEmpty()) n.text = "Carregando os jogos…";
            else if (total == 0) n.text = "Nenhum jogo hoje.";
            else if (favsOn) n.text = favs.isEmpty() ? "Nenhum time marcado. Na busca, aperte OK sobre o nome do clube para marcar a estrela." : "Nenhum jogo hoje dos seus times.";
            else n.text = "Nenhum jogo hoje nos campeonatos escolhidos. Abra \"Campeonatos\" para escolher mais.";
            rows.add(n);
        }
        String note = football.note();
        if (!note.isEmpty()) {
            Row n = new Row();
            n.type = NOTE;
            n.text = note;
            rows.add(n);
        }
        // A day (or a group without days) with two or more competitions gets "Abrir tudo" or "Fechar tudo" on its right
        for (int i = 0; i < rows.size(); i++) {
            Row h = rows.get(i);
            if ((h.type != HEADER && h.type != DAY) || !h.open) continue;
            int inside = 0;
            boolean anyOpen = false;
            for (int j = i + 1; j < rows.size() && rows.get(j).type != HEADER && rows.get(j).type != DAY; j++) {
                if (rows.get(j).type != COMP) continue;
                inside++;
                anyOpen |= rows.get(j).open;
            }
            h.bulk = inside < 2 ? 0 : anyOpen ? 2 : 1;
        }
        float y = 0;
        for (Row r : rows) {
            r.height = r.type == GAME ? gameHeight(r.game) : r.type == HEADER ? HEADER_H : r.type == FILTER ? FILTER_H
                    : r.type == COMP ? COMP_ROW_H : r.type == DAY ? DAY_H : NOTE_H;
            r.top = y;
            y += r.height + GAP;
        }
        int at = -1;
        if (wasKey != null) {
            for (int i = 0; i < rows.size(); i++) {
                Row r = rows.get(i);
                if (r.focusable() && wasKey.equals(r.type + "|" + r.group + "|" + (r.game == null ? r.date + r.text : r.game.date + r.game.time + r.game.home))) at = i;
            }
        }
        if (at < 0) {
            at = Math.min(focus, rows.size() - 1);
            while (at > 0 && !rows.get(at).focusable()) at--;
            if (at < 0 || !rows.get(at).focusable()) at = firstFocusable();
        }
        focus = Math.max(0, at);
        reveal();
        host.redraw();
    }

    private void addGroup(int group, String title, List<Football.Game> games) {
        if (games.isEmpty()) return;
        Row h = new Row();
        h.type = HEADER;
        h.group = group;
        h.text = title;
        h.count = games.size();
        h.open = !collapsed[group];
        rows.add(h);
        if (!h.open) return;
        // By competition, the one with the nearest game first, each with its flag; by start inside it (or all by start).
        games = new ArrayList<>(games);
        final java.util.Map<String, Long> first = firstStarts(games, null);
        final boolean flat = byTime;
        Collections.sort(games, new Comparator<Football.Game>() {
            @Override public int compare(Football.Game a, Football.Game b) {
                if (flat) return Long.compare(a.start, b.start);
                int o = Boolean.compare(!Football.isBrasileirao(a.competition), !Football.isBrasileirao(b.competition));
                if (o != 0) return o;      // the Brasileirão always first
                o = Boolean.compare(Football.isCzechLeague(a.competition), Football.isCzechLeague(b.competition));
                if (o != 0) return o;      // the Czech league always last
                o = Long.compare(first.get(a.competition), first.get(b.competition));
                if (o != 0) return o;
                o = Integer.compare(Football.order(a.competition), Football.order(b.competition));
                if (o != 0) return o;
                o = a.competition.compareToIgnoreCase(b.competition);
                return o != 0 ? o : Long.compare(a.start, b.start);
            }
        });
        String competition = null;
        boolean compShown = true;
        for (Football.Game g : games) {
            if (!flat && !g.competition.equals(competition)) {
                competition = g.competition;
                compShown = addComp(group, "", competition, games);
            }
            if (!compShown) continue;
            Row r = new Row();
            r.type = GAME;
            r.group = group;
            r.game = g;
            rows.add(r);
        }
    }

    /**
     * The start of each competition's nearest game, to list the competitions soonest first. With `sign` (the days groups)
     * the key is "date|competition" and the latest game counts for a past day (sign -1), so the order follows the day's list.
     */
    private static java.util.Map<String, Long> firstStarts(List<Football.Game> games, Integer sign) {
        java.util.Map<String, Long> out = new java.util.HashMap<>();
        for (Football.Game g : games) {
            String key = sign == null ? g.competition : g.date + "|" + g.competition;
            long s = sign != null && sign < 0 ? -g.start : g.start;
            Long old = out.get(key);
            if (old == null || s < old) out.put(key, s);
        }
        return out;
    }

    /** "2026-10-27" as "27/10". */
    private static String shortNumbers(String date) {
        return date.length() >= 10 ? date.substring(8, 10) + "/" + date.substring(5, 7) : date;
    }

    /** The days opened by hand in the "Próximos dias" and "Últimos 7 dias" groups (group + "|" + date). */
    private final Set<String> openDays = new HashSet<>();

    /** "Hoje 27/10", "Amanhã 28/10", "Ontem 26/10" or "qui. 29/10". */
    private static String dayTitle(String date) {
        String word = dayLabel(date);
        if (!word.equals("Hoje") && !word.equals("Amanhã") && !word.equals("Ontem")) {
            try {
                java.util.Calendar cal = java.util.Calendar.getInstance(TimeZone.getTimeZone("America/Sao_Paulo"));
                cal.setTimeInMillis(KEY_FORMAT.parse(date).getTime() + 12 * 3_600_000L);
                word = WEEKDAYS[cal.get(java.util.Calendar.DAY_OF_WEEK) - 1] + ".";
            } catch (ParseException e) {
                word = "";
            }
        }
        return word + "  " + shortNumbers(date);
    }

    /**
     * Games over several days, closed until opened: by day, and inside a day by competition. The last week's results come
     * latest first (`past`); the days ahead come soonest first.
     */
    private void addDaysGroup(int group, String title, List<Football.Game> games, final boolean past) {
        if (games.isEmpty()) return;
        final int sign = past ? -1 : 1;
        Row h = new Row();
        h.type = HEADER;
        h.group = group;
        h.text = title;
        h.count = games.size();
        h.open = !collapsed[group];
        rows.add(h);
        if (!h.open) return;
        games = new ArrayList<>(games);
        final java.util.Map<String, Long> first = firstStarts(games, sign);
        final boolean flat = byTime;
        Collections.sort(games, new Comparator<Football.Game>() {
            @Override public int compare(Football.Game a, Football.Game b) {
                int o = sign * a.date.compareTo(b.date);
                if (o != 0) return o;
                if (flat) return Long.compare(a.start, b.start);     // the days latest first, the games of a day by the clock
                o = Boolean.compare(!Football.isBrasileirao(a.competition), !Football.isBrasileirao(b.competition));
                if (o != 0) return o;      // the Brasileirão first in each day
                o = Boolean.compare(Football.isCzechLeague(a.competition), Football.isCzechLeague(b.competition));
                if (o != 0) return o;      // the Czech league last in each day
                o = Long.compare(first.get(a.date + "|" + a.competition), first.get(b.date + "|" + b.competition));
                if (o != 0) return o;
                o = Integer.compare(Football.order(a.competition), Football.order(b.competition));
                if (o != 0) return o;
                o = a.competition.compareToIgnoreCase(b.competition);
                return o != 0 ? o : sign * Long.compare(a.start, b.start);
            }
        });
        // Each day is a sub-section that opens on OK: its competitions, each with its games
        java.util.Map<String, Integer> perDay = new java.util.HashMap<>();
        for (Football.Game g : games) perDay.put(g.date, perDay.containsKey(g.date) ? perDay.get(g.date) + 1 : 1);
        String date = null, competition = null;
        boolean dayOpen = false, compShown = true;
        for (Football.Game g : games) {
            if (!g.date.equals(date)) {
                date = g.date;
                competition = null;
                dayOpen = openDays.contains(group + "|" + date);
                Row d = new Row();
                d.type = DAY;
                d.group = group;
                d.text = dayTitle(date);
                d.count = perDay.get(date);
                d.open = dayOpen;
                d.date = date;
                rows.add(d);
            }
            if (!dayOpen) continue;
            if (!flat && !g.competition.equals(competition)) {
                competition = g.competition;
                compShown = addComp(group, date, competition, games);
            }
            if (!compShown) continue;
            Row r = new Row();
            r.type = GAME;
            r.group = group;
            r.game = g;
            rows.add(r);
        }
    }

    /**
     * A competition's title in a group (and a day of it, `date`), with how many games it has there; true when it is open,
     * its games listed under it.
     */
    private boolean addComp(int group, String date, String competition, List<Football.Game> games) {
        Row c = new Row();
        c.type = COMP;
        c.group = group;
        c.date = date;
        c.text = competition;
        c.linked = Football.hasTable(competition) || Football.hasBracket(competition);
        boolean favorite = false;
        for (Football.Game g : games) {
            if (!g.competition.equals(competition) || !date.isEmpty() && !g.date.equals(date)) continue;
            c.count++;
            favorite |= isFavorite(g.home) || isFavorite(g.away);
        }
        Boolean chosen = compOpen.get(group + "|" + date + "|" + competition);
        // The finished games come closed, all but the Brasileirão's and the ones of the clubs with a star
        c.open = chosen != null ? chosen
                : (group != DONE_GROUP && group != PAST_GROUP) || Football.isBrasileirao(competition) || favorite;
        rows.add(c);
        return c.open;
    }

    private int firstFocusable() {
        for (int i = 0; i < rows.size(); i++) if (rows.get(i).focusable()) return i;
        return 0;
    }

    // MARK: - Focus

    /** The focus arrives from the tabs (top) or from the shelf (the row nearest the bottom of what shows). */
    void enter(boolean fromBottom) {
        if (!hasFocusable()) return;
        if (team) {      // the next game first, from the tabs or from the apps alike
            teamFocus = firstTeamFocus();
            host.redraw();
            return;
        }
        if (!fromBottom) {
            focus = firstFocusable();
        } else {
            int best = firstFocusable();
            for (int i = 0; i < rows.size(); i++) {
                Row r = rows.get(i);
                if (r.focusable() && r.top + r.height <= scroll.value + viewH) best = i;
            }
            focus = best;
        }
        reveal();
        host.redraw();
    }

    private boolean byTime;        // the list is all together by kickoff time (else by country and league)
    private boolean onMode;        // the focus is on the "Por liga / Por horário" button, left of the search button
    private boolean onSearch;      // the focus is on the search button, at the right end of the "Campeonatos" row
    private boolean onFavs;        // the focus is on the "Meus times" button, between the mode button and the search button
    private boolean favsOn;        // only the games of the clubs with a star
    private java.util.Set<String> favs = new java.util.LinkedHashSet<>();
    private static final float FAV_W = 300, TABLES_W = 210;
    private boolean onTables;      // the focus is on the "Tabelas" button
    private boolean onPhase;       // the focus is on the two phase buttons (group or league phase / knockout) at the top of the window
    private int phaseBtn;          // 0 = the table, 1 = the knockout
    private boolean menuReturn;    // a table opened from the tables window: Back goes back to it
    // The tables window: every competition with a table or a bracket, whether or not it has games in the next days
    private boolean menu;
    private int menuFocus, menuTop;
    private static final String[] MENU = {"Copa Libertadores", "Copa Sul-Americana", "Champions League", "Europa League", "Conference League",
            "Brasileirão - Série A", "Brasileirão - Série B", "Copa do Brasil", "Campeonato Inglês", "Campeonato Espanhol", "Campeonato Italiano",
            "Campeonato Alemão", "Campeonato Francês", "Campeonato Português", "Campeonato Neerlandês", "Campeonato Tcheco", "Campeonato Argentino", "Campeonato Mexicano",
            "Campeonato Uruguaio", "Campeonato Carioca", "Campeonato Paulista",
            "MLS", "AFC Champions League", "Eurocopa", "Copa América", "Copa Africana de Nações", "Copa do Rei", "Copa da Alemanha", "Copa Itália", "Copa da Inglaterra",
            "UEFA Nations League - A"};
    static {
        java.util.Arrays.sort(MENU, Football.LIST_ORDER);
    }
    private boolean darkMode;      // set by draw(): the symbols have a dark version

    /** Whether Left and Right mean something here (HomeView otherwise keeps them for itself): on the "Campeonatos" row. */
    boolean wantsSideways() {
        if (team) return true;      // the Flamengo tab: Left opens the years before
        if (focus < 0 || focus >= rows.size()) return false;
        Row r = rows.get(focus);
        return r.type == FILTER || r.type == COMP && r.linked || r.bulk > 0;
    }

    int move(int dx, int dy) {
        if (choosing) {
            int next = Math.max(0, Math.min(options.size() - 1, choiceFocus + dy));
            if (next == choiceFocus) return STAY;
            choiceFocus = next;
            host.redraw();
            return MOVED;
        }
        if (table) return moveTable(dx, dy);
        if (menu) {
            int to = Math.max(0, Math.min(MENU.length - 1, menuFocus + dy));
            if (dy == 0 || to == menuFocus) return STAY;
            menuFocus = to;
            host.redraw();
            return MOVED;
        }
        if (searching) return moveSearch(dx, dy);
        if (hist) return moveHistory(dx, dy);
        if (picker) return movePicker(dy);
        if (calendar) {
            if (dx < 0) {      // Left: the years before
                openHistory();
                return MOVED;
            }
            return moveCalendar(dy);
        }
        if (team) {      // the tab's own list: Up and Down go through the games, Left opens the years before
            if (dx < 0) {
                openHistory();
                return MOVED;
            }
            if (dx != 0 || dy == 0) return STAY;
            int next = teamFocus + dy;
            if (next < firstTeamFocus()) return TOP;
            if (next >= teamSeq.size()) return BOTTOM;
            teamFocus = next;
            marqueeT = 0;
            host.redraw();
            return MOVED;
        }
        if (dx != 0) {      // on the "Campeonatos" row, Left and Right go between it, the mode button and the search button
            if (!wantsSideways()) return STAY;
            if (rows.get(focus).type == COMP || rows.get(focus).bulk > 0) {      // a title and its button on the right
                if (onCompBtn == dx > 0) return STAY;
                onCompBtn = dx > 0;
                host.redraw();
                return MOVED;
            }
            // left to right: Campeonatos, Meus times, Tabelas, Por liga, search
            int slot = onSearch ? 4 : onMode ? 3 : onTables ? 2 : onFavs ? 1 : 0;
            int to = Math.max(0, Math.min(4, slot + (dx > 0 ? 1 : -1)));
            if (to == slot) return STAY;
            onFavs = to == 1;
            onTables = to == 2;
            onMode = to == 3;
            onSearch = to == 4;
            host.redraw();
            return MOVED;
        }
        if (dy == 0) return STAY;
        onSearch = false;
        onMode = false;
        onFavs = false;
        onTables = false;
        onCompBtn = false;
        int i = focus + dy;
        while (i >= 0 && i < rows.size() && !rows.get(i).focusable()) i += dy;
        if (i < 0) return TOP;
        if (i >= rows.size()) return BOTTOM;
        focus = i;
        marqueeT = 0;
        reveal();
        host.redraw();
        return MOVED;
    }

    /** Scrolls so the focused row, and the header above a game when it is first, shows with some room. */
    private void reveal() {
        if (focus < 0 || focus >= rows.size()) return;
        Row r = rows.get(focus);
        float top = r.top, bottom = r.top + r.height;
        if (focus == firstFocusable()) top = 0;
        if (top < scroll.target) scroll.target = top;
        else if (bottom > scroll.target + viewH) scroll.target = bottom - viewH;
        float max = Math.max(0, lastBottom() - viewH);
        scroll.target = Math.max(0, Math.min(max, scroll.target));
    }

    private float lastBottom() {
        return rows.isEmpty() ? 0 : rows.get(rows.size() - 1).top + rows.get(rows.size() - 1).height;
    }

    /** Advances the scrolling; true while it moves (HomeView redraws the layer). */
    boolean step(float dt) {
        boolean moving = scroll.step(dt);
        moving |= pickScroll.step(dt);
        moving |= calScroll.step(dt);
        moving |= histScroll.step(dt);
        if (marqueeOn) {   // the focused row's channel text is longer than its room: it keeps scrolling
            marqueeT += dt;
            moving = true;
            marqueeOn = false;   // the next draw sets it again, if the text is still on screen and still too long
        }
        return moving;
    }

    private boolean marqueeOn;     // set while drawing: a focused text is scrolling
    private float marqueeT;        // seconds since the focus last moved

    /**
     * The "where to watch" text, right-aligned. When it doesn't fit, the unfocused row ends it with "…" and the focused one
     * scrolls it sideways (a pause at each end), at the same size, so all of it can be read.
     */
    private void drawWhere(Canvas c, float k, String text, float right, float baseline, float avail, Paint paint, boolean focused) {
        float width = paint.measureText(text);
        if (width <= avail) {
            c.drawText(text, right - width, baseline, paint);
            return;
        }
        if (!focused) {
            String s = ellipsize(text, paint, avail);
            c.drawText(s, right - paint.measureText(s), baseline, paint);
            return;
        }
        marqueeOn = true;
        float over = width - avail, speed = 70 * k, pause = 1.4f, travel = over / speed, cycle = pause * 2 + travel;
        float t = marqueeT % cycle;
        float offset = t < pause ? 0 : t < pause + travel ? (t - pause) * speed : over;
        c.save();
        c.clipRect(right - avail, baseline - 44 * k, right, baseline + 16 * k);
        c.drawText(text, right - avail - offset, baseline, paint);
        c.restore();
    }

    // MARK: - OK and Back

    void activate() {
        if (choosing) {
            Football.Channel pick = options.get(choiceFocus);
            choosing = false;
            if (!openOne(pick)) host.toast("Não consegui abrir " + pick.name + ".");
            host.redraw();
            return;
        }
        if (menu) {
            menu = false;
            openTable(MENU[menuFocus]);
            menuReturn = true;
            return;
        }
        if (table) {
            if (onPhase && hasBothPhases()) {
                roundMode = hasRoundPhase() && phaseBtn == phases() - 1;
                bracketMode = !roundMode && phaseBtn == 1;
                bracketOpened = false;
                roundOpened = false;
                tableFocus = 0;
                tableTop = 0;
                tableTick.removeCallbacks(tableRefresh);
                tableTick.post(tableRefresh);
                host.redraw();
            } else if (!onPhase && !bracketMode && !roundMode) {
                openClub();
            }
            return;
        }
        if (searching) {
            pressSearch();
            return;
        }
        if (hist) {
            pressHistory();
            return;
        }
        if (picker) {
            togglePick();
            return;
        }
        if (calendar) {
            if (calFocus >= 0 && calFocus < cal.size()) openChannel(cal.get(calFocus));
            return;
        }
        if (team) {      // where to watch the next game, a later one's channels, or a result's goals
            if (teamFocus >= 0 && teamFocus < teamSeq.size() && teamSeq.get(teamFocus) != null) openChannel(teamSeq.get(teamFocus));
            return;
        }
        if (focus < 0 || focus >= rows.size()) return;
        Row r = rows.get(focus);
        switch (r.type) {
            case FILTER:
                if (onSearch) {
                    histSearch = false;
                    openSearch();
                } else if (onTables) {
                    menu = true;
                    menuFocus = 0;
                    menuTop = 0;
                    host.redraw();
                } else if (onFavs) {
                    favsOn = !favsOn;
                    Prefs.setFootballFavs(favsOn);
                    rebuild();
                } else if (onMode) {
                    byTime = !byTime;
                    Prefs.setFootballByTime(byTime);
                    rebuild();
                } else {
                    openPicker();
                }
                break;
            case DAY:
                if (onCompBtn && r.bulk > 0) {
                    openAll(r.bulk == 1);
                    break;
                }
                String key = r.group + "|" + r.date;
                if (!openDays.remove(key)) openDays.add(key);
                rebuild();
                break;
            case HEADER:
                if (onCompBtn && r.bulk > 0) {
                    openAll(r.bulk == 1);
                    break;
                }
                collapsed[r.group] = r.open;
                rebuild();
                break;
            case GAME:
                openChannel(r.game);
                break;
            case COMP:
                if (onCompBtn && r.linked) {
                    menuReturn = false;
                    openTable(r.text);
                } else {      // opens or closes its games
                    compOpen.put(r.group + "|" + r.date + "|" + r.text, !r.open);
                    rebuild();
                }
                break;
            case CARD:
                openCalendar();
                break;
            default:
                break;
        }
    }

    /** Opens (or closes) every competition under the focused day or group, as if each had its OK. */
    private void openAll(boolean open) {
        for (int j = focus + 1; j < rows.size() && rows.get(j).type != HEADER && rows.get(j).type != DAY; j++) {
            Row c = rows.get(j);
            if (c.type == COMP) compOpen.put(c.group + "|" + c.date + "|" + c.text, open);
        }
        rebuild();
    }

    boolean back() {
        if (table && clubCard) {
            clubCard = false;
            host.redraw();
            return true;
        }
        if (table && menuReturn) {      // opened from the tables window: Back goes to it
            table = false;
            menuReturn = false;
            menu = true;
            tableTick.removeCallbacks(tableRefresh);
            host.redraw();
            return true;
        }
        if (menu) {
            menu = false;
            host.redraw();
            return true;
        }
        if (choosing) {
            choosing = false;
            host.redraw();
            return true;
        }
        if (table) {
            table = false;
            tableTick.removeCallbacks(tableRefresh);
            host.redraw();
            return true;
        }
        if (searching) {
            searching = false;
            host.redraw();
            return true;
        }
        if (hist) {
            hist = false;
            host.redraw();
            return true;
        }
        if (calendar) {
            calendar = false;
            host.redraw();
            return true;
        }
        if (!picker) return false;
        picker = false;
        rebuild();
        return true;
    }

    /** Closes every window on top of the list (table, calendar, search, menu...): the Home button. */
    void closeWindows() {
        for (int guard = 0; guard < 8 && pickerOpen(); guard++) if (!back()) break;
        tableTick.removeCallbacks(tableRefresh);
    }

    boolean pickerOpen() {
        return menu || picker || calendar || hist || choosing || searching || table;
    }


    /** "Tabelas": the competitions that have a table or a bracket, to open one whether or not it plays in the next days. */
    private void drawMenu(Canvas c, float k, float night, RectF area, int ink, int dim) {
        fill.setColor(0x99000000);
        c.drawRect(area.left - EDGE * k, area.top - EDGE * k, area.right + EDGE * k, area.bottom + EDGE * k, fill);
        RectF panel = pickPanel, line = pickLine;
        float w = 860 * k, rowH = 60 * k;
        panel.set(area.centerX() - w / 2, area.top - 6 * k, area.centerX() + w / 2, area.bottom + 6 * k);
        fill.setColor(mix(0xFFF2F2F7, 0xFF2C2C2E, night));
        c.drawRoundRect(panel, 26 * k, 26 * k, fill);
        title.setColor(ink);
        c.drawText("Tabelas e chaveamentos", panel.left + 40 * k, panel.top + 62 * k, title);
        int visible = Math.max(3, (int) ((panel.height() - 150 * k) / rowH));
        if (menuFocus < menuTop) menuTop = menuFocus;
        if (menuFocus >= menuTop + visible) menuTop = menuFocus - visible + 1;
        menuTop = Math.max(0, Math.min(menuTop, Math.max(0, MENU.length - visible)));
        for (int i = menuTop; i < Math.min(MENU.length, menuTop + visible); i++) {
            float y = panel.top + 84 * k + (i - menuTop) * rowH;
            boolean on = i == menuFocus;
            line.set(panel.left + 16 * k, y, panel.right - 16 * k, y + rowH - 6 * k);
            if (on) {
                fill.setColor(0xFF0A84FF);
                c.drawRoundRect(line, 14 * k, 14 * k, fill);
            }
            float bw = badge(c, k, MENU[i], panel.left + 36 * k, line.centerY(), 36 * k, night > 0.5f);
            strong.setColor(on ? 0xFFFFFFFF : ink);
            strong.setTextSize(28 * k);
            c.drawText(MENU[i], panel.left + 36 * k + Math.max(bw, 36 * k) + 18 * k, line.centerY() + Ui.halfCap(strong), strong);
            strong.setTextSize(30 * k);
            String kind = Football.hasTable(MENU[i]) && Football.hasBracket(MENU[i]) ? "tabela e mata-mata" : Football.hasBracket(MENU[i]) ? "mata-mata" : "tabela";
            meta.setColor(on ? 0xDDFFFFFF : dim);
            c.drawText(kind, panel.right - 40 * k - meta.measureText(kind), line.centerY() + Ui.halfCap(meta), meta);
        }
        meta.setColor(dim);
        c.drawText("↑ ↓ competição · OK abre · Voltar fecha", panel.left + 40 * k, panel.bottom - 22 * k, meta);
    }

    // MARK: - A competition's table

    private void openTable(String competition) {
        table = true;
        tableComp = competition;
        bracketMode = !Football.hasTable(competition) && Football.hasBracket(competition);
        bracketOpened = false;
        roundMode = false;
        roundOpened = false;
        onPhase = false;
        clubCard = false;
        tableGroup = 0;
        tableFocus = 0;
        tableTop = 0;
        tableTick.removeCallbacks(tableRefresh);
        tableTick.post(tableRefresh);
        host.redraw();
    }

    /** Whether a game of the open table's competition is on now (the table is then fetched every minute). */
    private boolean tableLive() {
        for (Football.Game g : football.games()) if (g.status == Football.LIVE && g.competition.equals(tableComp)) return true;
        return false;
    }

    /** A group with more clubs than this goes on two sheets side by side: a league has 16 to 20, a cup group 4. */
    private static final int SPLIT_OVER = 8;

    /** The window's views: the table, the cup's knockout (if it has one) and the round (for leagues ESPN tables). */
    private boolean hasBracketPhase() {
        return Football.hasTable(tableComp) && Football.hasBracket(tableComp);
    }

    private boolean hasRoundPhase() {
        return Football.hasTable(tableComp) && Football.hasRounds(tableComp);
    }

    private int phases() {
        return 1 + (hasBracketPhase() ? 1 : 0) + (hasRoundPhase() ? 1 : 0);
    }

    private boolean hasBothPhases() {
        return phases() > 1;
    }

    private int currentPhase() {
        return roundMode ? phases() - 1 : bracketMode ? 1 : 0;
    }

    /** Left and Right on the phase buttons; Down goes back to the list; Up from the first club or tie reaches them. */
    private int movePhase(int dx, int dy) {
        if (onPhase) {
            if (dx != 0) {
                int to = Math.max(0, Math.min(phases() - 1, phaseBtn + (dx > 0 ? 1 : -1)));
                if (to == phaseBtn) return STAY;
                phaseBtn = to;
            } else if (dy > 0) {
                onPhase = false;
            } else {
                return STAY;
            }
            host.redraw();
            return MOVED;
        }
        if (dy < 0 && hasBothPhases() && tableFocus == 0) {
            onPhase = true;
            phaseBtn = currentPhase();
            host.redraw();
            return MOVED;
        }
        return -1;      // not for the buttons
    }

    /** The two phase buttons, from `x` to the right, top at `top` (beside the competition's name): "Fase de grupos" (or "Fase de liga") and "Mata-mata". */
    private void drawPhaseButtons(Canvas c, float k, float night, float x, float top, int ink, int dim) {
        if (!hasBothPhases()) return;
        // Only UEFA's three club cups play a league phase; the others (AFC's, CONMEBOL's, the national teams' cups) have groups
        boolean league = !tableComp.contains("AFC") && (tableComp.contains("Champions League") || tableComp.contains("Europa League")
                || tableComp.contains("Conference League"));
        String first = league ? "Fase de liga" : "Fase de grupos";
        boolean serieB = Football.serieB(tableComp);       // a league with a promotion playoff after it
        boolean mexico = tableComp.contains("Mexicano");      // a league, then the Liguilla
        boolean leagueThenPlayoffs = mexico || tableComp.contains("Argentino") || tableComp.contains("MLS") || tableComp.contains("Neerlandês");
        String[] labels = new String[phases()];
        labels[0] = !hasBracketPhase() || serieB || leagueThenPlayoffs ? "Classificação" : first;
        if (hasBracketPhase()) labels[1] = serieB ? "Playoff" : mexico ? "Liguilla" : "Mata-mata";
        if (hasRoundPhase()) labels[labels.length - 1] = "Rodada";
        RectF pill = pickLine;
        float h = 52 * k, gap = 12 * k;
        for (int i = 0; i < labels.length; i++) {
            float w = strong.measureText(labels[i]) * 0.8f + 44 * k;
            boolean current = i == currentPhase();
            boolean on = onPhase && i == phaseBtn;
            pill.set(x, top, x + w, top + h);
            fill.setColor(on ? 0xFF0A84FF : current ? mix(0x330A84FF, 0x660A84FF, night) : mix(0xFFE5E5EA, 0xFF48484A, night));
            c.drawRoundRect(pill, h / 2, h / 2, fill);
            strong.setTextSize(24 * k);
            strong.setColor(on ? 0xFFFFFFFF : current ? mix(0xFF0A6FDB, 0xFF6CB4FF, night) : ink);
            c.drawText(labels[i], pill.left + 22 * k, pill.centerY() + Ui.halfCap(strong), strong);
            strong.setTextSize(30 * k);
            x += w + gap;
        }
    }

    private int moveTable(int dx, int dy) {
        if (clubCard) return STAY;
        int phase = movePhase(dx, dy);
        if (phase >= 0) return phase;
        if (bracketMode) return moveBracket(dx, dy);
        if (roundMode) return moveRound(dx);
        Football.Table t = football.table(tableComp);
        if (t == null || t.groups.isEmpty()) return STAY;
        if (quadrants(t)) return moveQuadrants(t, dx, dy);
        int size = t.groups.get(Math.min(tableGroup, t.groups.size() - 1)).size();
        boolean split = size > SPLIT_OVER;
        int half = (size + 1) / 2;
        if (dx != 0) {
            if (split) {      // Left and Right go between the two sheets; past the last one, to the next group
                if (dx > 0 && tableFocus < half) {
                    tableFocus = Math.min(size - 1, tableFocus + half);
                    host.redraw();
                    return MOVED;
                }
                if (dx < 0 && tableFocus >= half) {
                    tableFocus -= half;
                    host.redraw();
                    return MOVED;
                }
            }
            int to = Math.max(0, Math.min(t.groups.size() - 1, tableGroup + (dx > 0 ? 1 : -1)));
            if (to == tableGroup) return STAY;
            tableGroup = to;
            tableFocus = 0;
            host.redraw();
            return MOVED;
        }
        int lo = split && tableFocus >= half ? half : 0, hi = split && tableFocus < half ? half - 1 : size - 1;
        int to = Math.max(lo, Math.min(hi, tableFocus + dy));
        if (to == tableFocus) return STAY;
        tableFocus = to;
        host.redraw();
        return MOVED;
    }

    /** A few small groups (a Nations League division, a cup's four groups): all on one screen, in a grid of two by two. */
    private static boolean quadrants(Football.Table t) {
        if (t.groups.size() < 2 || t.groups.size() > 4) return false;
        for (int i = 0; i < t.groups.size(); i++) {
            if (t.groups.get(i).size() > 6 || t.names.get(i).isEmpty()) return false;
        }
        return true;
    }

    /** Left and Right go between the groups of a row, Up and Down between the clubs and, past an edge, to the other row of groups. */
    private int moveQuadrants(Football.Table t, int dx, int dy) {
        int n = t.groups.size();
        tableGroup = Math.max(0, Math.min(tableGroup, n - 1));
        int col = tableGroup % 2, row = tableGroup / 2;
        if (dx != 0) {
            int to = tableGroup + (dx > 0 ? 1 : -1);
            if ((dx > 0 && col == 1) || (dx < 0 && col == 0) || to < 0 || to >= n) return STAY;
            tableGroup = to;
            tableFocus = Math.min(tableFocus, t.groups.get(to).size() - 1);
            host.redraw();
            return MOVED;
        }
        int size = t.groups.get(tableGroup).size();
        int to = tableFocus + dy;
        if (to < 0) {
            if (row == 0) return STAY;
            tableGroup -= 2;
            tableFocus = Math.min(tableFocus, t.groups.get(tableGroup).size() - 1);
        } else if (to >= size) {
            if (row == 1 || tableGroup + 2 >= n) return STAY;
            tableGroup += 2;
            tableFocus = 0;
        } else {
            tableFocus = to;
        }
        host.redraw();
        return MOVED;
    }

    /** OK on the club in focus: its next game in this competition. */
    private void openClub() {
        Football.Table t = football.table(tableComp);
        if (t == null || t.groups.isEmpty()) return;
        List<Football.Standing> rows = t.groups.get(Math.max(0, Math.min(tableGroup, t.groups.size() - 1)));
        if (tableFocus < 0 || tableFocus >= rows.size()) return;
        Football.Standing s = rows.get(tableFocus);
        if (t.league.isEmpty() || s.id.isEmpty()) {
            host.toast("Sem calendário deste clube nesta competição.");
            return;
        }
        clubRow = s;
        clubLeague = t.league;
        clubCard = true;
        football.nextOf(clubLeague, s.id, tableComp, new Runnable() {
            @Override public void run() { if (clubCard) host.redraw(); }
        });
        host.redraw();
    }

    /** The club's card over the table: its next games in the competition, or why there are none. */
    private void drawClubCard(Canvas c, float k, float night, RectF panel, int ink, int dim) {
        List<Football.Game> games = football.nextOf(clubLeague, clubRow.id, tableComp, null);
        float w = Math.min(panel.width() - 80 * k, 1100 * k), rowH = 92 * k;
        float h = (games == null || games.isEmpty() ? 300 : 215 + 92 * games.size()) * k;
        RectF card = new RectF(panel.centerX() - w / 2, panel.centerY() - h / 2, panel.centerX() + w / 2, panel.centerY() + h / 2);
        fill.setColor(0x66000000);
        card.offset(0, 10 * k);
        c.drawRoundRect(card, 26 * k, 26 * k, fill);
        card.offset(0, -10 * k);
        fill.setColor(mix(0xFFFFFFFF, 0xFF3A3A3C, night));
        c.drawRoundRect(card, 26 * k, 26 * k, fill);
        fill.setStyle(Paint.Style.STROKE);
        fill.setStrokeWidth(3 * k);
        fill.setColor(mix(0x40000000, 0x80FFFFFF, night));
        c.drawRoundRect(card, 26 * k, 26 * k, fill);
        fill.setStyle(Paint.Style.FILL);
        strong.setColor(ink);
        strong.setTextSize(30 * k);
        c.drawText(ellipsize("Próximos jogos - " + clubRow.team, strong, w - 80 * k), card.left + 40 * k, card.top + 62 * k, strong);
        meta.setColor(dim);
        c.drawText(ellipsize(tableComp, meta, w - 80 * k), card.left + 40 * k, card.top + 100 * k, meta);
        if (games == null || games.isEmpty()) {
            String s = games == null ? "Buscando o calendário…" : "Sem jogo marcado nesta competição.";
            c.drawText(s, card.centerX() - meta.measureText(s) / 2, card.centerY() + 30 * k, meta);
        } else {
            SimpleDateFormat dayFmt = new SimpleDateFormat("EEE, d MMM", Ui.locale());
            dayFmt.setTimeZone(TimeZone.getTimeZone("America/Sao_Paulo"));
            float mid = card.centerX() + 100 * k, nameW = 250 * k;
            for (int i = 0; i < games.size(); i++) {
                Football.Game g = games.get(i);
                float cy = card.top + 150 * k + rowH * i + rowH / 2 - 10 * k;
                if (i % 2 == 0) {
                    fill.setColor(mix(0x0F000000, 0x14FFFFFF, night));
                    pickLine.set(card.left + 24 * k, cy - rowH / 2 + 4 * k, card.right - 24 * k, cy + rowH / 2 - 4 * k);
                    c.drawRoundRect(pickLine, 12 * k, 12 * k, fill);
                }
                strong.setTextSize(26 * k);
                strong.setColor(ink);
                c.drawText(dayFmt.format(new java.util.Date(g.start)), card.left + 44 * k, cy - 4 * k, strong);
                meta.setColor(dim);
                c.drawText(g.time, card.left + 44 * k, cy + 30 * k, meta);
                String home = ellipsize(g.home, strong, nameW), away = ellipsize(g.away, strong, nameW);
                float hx = mid - 40 * k, ax = mid + 40 * k;
                c.drawText(home, hx - 52 * k - strong.measureText(home), cy + Ui.halfCap(strong), strong);
                crest(c, hx - 24 * k, cy, 46 * k, g.homeLogo, Crests.SMALL);
                c.drawText("x", mid - strong.measureText("x") / 2, cy + Ui.halfCap(strong), strong);
                crest(c, ax + 24 * k, cy, 46 * k, g.awayLogo, Crests.SMALL);
                c.drawText(away, ax + 52 * k, cy + Ui.halfCap(strong), strong);
            }
            strong.setTextSize(30 * k);
        }
        String hint = "Voltar fecha";
        meta.setColor(dim);
        c.drawText(hint, card.centerX() - meta.measureText(hint) / 2, card.bottom - 18 * k, meta);
    }

    /** The table over the whole screen: points first, a league's clubs on two sheets side by side, the zones' colors and a mark on the clubs playing now or today. */
    private void drawTable(Canvas c, float k, float night, RectF area, int ink, int dim) {
        if (bracketMode) {
            drawBracket(c, k, night, area, ink, dim);
            return;
        }
        if (roundMode) {
            drawRound(c, k, night, area, ink, dim);
            return;
        }
        fill.setColor(0x80000000);
        c.drawRect(0, 0, c.getWidth(), c.getHeight(), fill);
        Football.Table t = football.table(tableComp);
        boolean ready = t != null && !t.groups.isEmpty();
        List<Football.Standing> rows = ready ? t.groups.get(Math.max(0, Math.min(tableGroup, t.groups.size() - 1))) : null;
        boolean quad = ready && quadrants(t);
        boolean split = ready && !quad && rows.size() > SPLIT_OVER;
        RectF panel = pickPanel;
        float w = (split || quad ? 1880 : 1000) * k;
        // Wide enough for the whole name and the phase buttons ("Copa Africana de Nações" was cut in the narrow window)
        w = Math.max(w, Math.min(1880 * k, title.measureText(tableComp) + (80 + (hasBothPhases() ? 430 : 0)) * k));
        // The bottom lines: the keys on the left, the time on the right; when both don't fit side by side, the keys go a line up
        String updated = "", hint = "";
        boolean twoLines = false;
        if (ready) {
            SimpleDateFormat f = new SimpleDateFormat("HH:mm", Locale.US);
            f.setTimeZone(TimeZone.getTimeZone("America/Sao_Paulo"));
            updated = "Atualizada às " + f.format(t.at) + (tableLive() ? " · ao vivo, ★ = placar parcial (mesma cor: jogam entre si)" : "");
            hint = "OK próximo jogo · " + (quad ? "↑ ↓ ← → clubes e grupos" : (split ? "↑ ↓ clubes · ← → folhas" : "↑ ↓ clubes") + (t.groups.size() > 1 ? " e grupos" : "")) + (hasBothPhases() ? " · ↑ fase" : "") + " · Voltar fecha";
            twoLines = meta.measureText(hint) + 40 * k + meta.measureText(updated) > w - 80 * k;
        }
        float foot = (twoLines ? 134 : 100) * k;
        // The window is as tall as its table needs (up to the whole screen): the title and groups line, the clubs of one sheet, the legend
        float need = ready ? ((t.names.get(Math.max(0, Math.min(tableGroup, t.groups.size() - 1))).isEmpty() ? 118 : 160) + 14 + 72 * (split ? (rows.size() + 1) / 2 : rows.size())) * k + foot : 330 * k;
        if (quad) {
            int most = 0;
            for (List<Football.Standing> g : t.groups) most = Math.max(most, g.size());
            need = (100 + (t.groups.size() > 2 ? 2 : 1) * (80 + 56 * most + 18)) * k + foot;
        }
        float h = Math.max(330 * k, Math.min(980 * k, need));
        panel.set(area.centerX() - w / 2, 540 * k - h / 2, area.centerX() + w / 2, 540 * k + h / 2);
        panel.offset(0, 10 * k);
        fill.setColor(0x66000000);
        c.drawRoundRect(panel, 26 * k, 26 * k, fill);
        panel.offset(0, -10 * k);
        fill.setColor(mix(0xFFF2F2F7, 0xFF2C2C2E, night));
        c.drawRoundRect(panel, 26 * k, 26 * k, fill);
        fill.setStyle(Paint.Style.STROKE);
        fill.setStrokeWidth(3 * k);
        fill.setColor(mix(0x40000000, 0x80FFFFFF, night));
        c.drawRoundRect(panel, 26 * k, 26 * k, fill);
        fill.setStyle(Paint.Style.FILL);
        float left = panel.left + 40 * k;
        title.setColor(ink);
        float titleW = Math.min(title.measureText(tableComp), w - 80 * k - (hasBothPhases() ? 400 : 0) * k);
        c.drawText(ellipsize(tableComp, title, titleW), left, panel.top + 62 * k, title);
        drawPhaseButtons(c, k, night, left + titleW + 28 * k, panel.top + 22 * k, ink, dim);
        meta.setColor(dim);
        if (!ready) {
            String s = t == null ? "Carregando a tabela…" : !t.stale.isEmpty() ? "Sem edição em andamento (a última: " + t.stale + ")." : "Tabela indisponível agora.";
            c.drawText(s, panel.centerX() - meta.measureText(s) / 2, panel.centerY(), meta);
            String back = "Voltar fecha";
            c.drawText(back, panel.centerX() - meta.measureText(back) / 2, panel.bottom - 24 * k, meta);
            return;
        }
        tableGroup = Math.max(0, Math.min(tableGroup, t.groups.size() - 1));
        c.drawText(updated, panel.right - 40 * k - meta.measureText(updated), panel.bottom - 16 * k, meta);
        String group = t.names.get(tableGroup);
        float headY = panel.top + (group.isEmpty() ? 118 : 160) * k;
        if (!group.isEmpty() && !quad) {
            String g = (tableGroup > 0 ? "◀  " : "") + group + "  (" + (tableGroup + 1) + " de " + t.groups.size() + ")"
                    + (tableGroup + 1 < t.groups.size() ? "  ▶" : "");
            strong.setColor(ink);
            c.drawText(g, left, panel.top + 112 * k, strong);
        }
        tableFocus = Math.max(0, Math.min(tableFocus, rows.size() - 1));
        List<Football.Game> today = new ArrayList<>();
        for (Football.Game g : football.games()) {
            if (g.competition.equals(tableComp) && (g.status == Football.LIVE || (g.status == Football.UPCOMING && g.date.equals(Football.today())))) today.add(g);
        }
        Set<String> zones = new java.util.LinkedHashSet<>();
        Map<String, Integer> zoneColor = new HashMap<>();
        for (List<Football.Standing> g : t.groups) {
            if (!quad && g != rows) continue;
            for (Football.Standing s : g) {
                if (!s.zone.isEmpty()) {
                    zones.add(s.zone);
                    zoneColor.put(s.zone, s.color);
                }
            }
        }
        float sheetW = 880 * k, gap = 20 * k;
        int perSheet = split ? (rows.size() + 1) / 2 : rows.size();
        float rowH = Math.min(72 * k, (panel.bottom - headY - 14 * k - foot) / Math.max(1, perSheet));      // 36 clubs (the league phase) fit as well
        int half = split ? (rows.size() + 1) / 2 : rows.size();
        float x0 = split ? panel.left + 30 * k : panel.centerX() - sheetW / 2;
        if (quad) {
            float blockH = 80 * k + 56 * k * quadMost(t) + 18 * k;
            for (int q = 0; q < t.groups.size(); q++) {
                float qx = panel.left + 30 * k + (q % 2) * (sheetW + gap), qy = panel.top + 100 * k + (q / 2) * blockH;
                strong.setTextSize(26 * k);
                strong.setColor(q == tableGroup ? ink : dim);
                c.drawText(t.names.get(q), qx + 18 * k, qy + 26 * k, strong);
                strong.setTextSize(30 * k);
                drawSheet(c, k, night, qx, qy + 62 * k, 56 * k, t.groups.get(q), 0, t.groups.get(q).size(), today, ink, dim, q == tableGroup);
            }
        } else {
            drawSheet(c, k, night, x0, headY, rowH, rows, 0, half, today, ink, dim, true);
            if (split) drawSheet(c, k, night, x0 + sheetW + gap, headY, rowH, rows, half, rows.size(), today, ink, dim, true);
        }
        // The legend: the zones' colors
        float lx = left, ly = panel.bottom - foot + 50 * k;
        meta.setColor(dim);
        for (String z : zones) {
            if (lx + 26 * k + meta.measureText(z) > panel.right - 40 * k) break;      // only whole names: none cut at the edge
            fill.setColor(zoneColor.get(z));
            c.drawCircle(lx + 8 * k, ly - 7 * k, 8 * k, fill);
            c.drawText(z, lx + 26 * k, ly, meta);
            lx += 26 * k + meta.measureText(z) + 34 * k;
        }
        c.drawText(hint, panel.left + 40 * k, panel.bottom - (twoLines ? 50 : 16) * k, meta);
        if (clubCard && clubRow != null) drawClubCard(c, k, night, panel, ink, dim);
    }

    /** One sheet of the table: the column heads, then the clubs from `from` up to `to`. Points come first, right after the club. */
    private static int quadMost(Football.Table t) {
        int most = 0;
        for (List<Football.Standing> g : t.groups) most = Math.max(most, g.size());
        return most;
    }

    private void drawSheet(Canvas c, float k, float night, float x0, float headY, float rowH, List<Football.Standing> rows,
                           int from, int to, List<Football.Game> today, int ink, int dim, boolean focusHere) {
        float sheetW = 880 * k;
        RectF line = pickLine;
        // Right edges: even steps, and the goal difference ("+25") gets a wider one and 24 px from the row's end
        float[] right = {430, 514, 598, 682, 766, 856};
        String[] heads = {"Pts", "J", "V", "E", "D", "SG"};
        meta.setColor(dim);
        c.drawText("#", x0 + 18 * k, headY, meta);
        c.drawText("Clube", x0 + 128 * k, headY, meta);
        for (int i = 0; i < heads.length; i++) c.drawText(heads[i], x0 + right[i] * k - meta.measureText(heads[i]), headY, meta);
        float top = headY + 14 * k;
        for (int i = from; i < to; i++) {
            Football.Standing s = rows.get(i);
            float y = top + (i - from) * rowH;
            boolean on = focusHere && i == tableFocus && !onPhase;
            line.set(x0, y + 2 * k, x0 + sheetW, y + rowH - 2 * k);
            if (on) {
                fill.setColor(0xFF0A84FF);
                c.drawRoundRect(line, 12 * k, 12 * k, fill);
            } else if ((i - from) % 2 == 0) {
                fill.setColor(mix(0x0F000000, 0x14FFFFFF, night));
                c.drawRoundRect(line, 12 * k, 12 * k, fill);
            }
            float mid = y + rowH / 2;
            if (s.color != 0) {
                // A thick, vivid bar that is the row's own left edge: the row's rounded shape, cut straight after 12 px
                c.save();
                c.clipRect(line.left, line.top, line.left + 12 * k, line.bottom);
                fill.setColor(s.color);
                c.drawRoundRect(line, 12 * k, 12 * k, fill);
                c.restore();
            }
            strong.setColor(on ? 0xFFFFFFFF : ink);
            strong.setTextSize(26 * k);
            c.drawText(String.valueOf(s.rank), x0 + 18 * k, mid + Ui.halfCap(strong), strong);
            crest(c, x0 + 86 * k, mid, 38 * k, s.logo, Crests.SMALL);
            String clubName = ellipsize(s.team, strong, 236 * k);
            c.drawText(clubName, x0 + 128 * k, mid + Ui.halfCap(strong), strong);
            if (s.live) {       // playing now: the line counts the score so far; a star, the same color for the two clubs of a game
                strong.setColor(on ? 0xFFFFFFFF : PAIR_COLORS[Math.max(0, s.pair - 1) % PAIR_COLORS.length]);
                float starSize = strong.getTextSize();
                float starX = x0 + 128 * k + strong.measureText(clubName) + 12 * k;
                strong.setTextSize(24 * k);
                c.drawText("★", starX, mid + Ui.halfCap(strong), strong);
                strong.setTextSize(starSize);
            }
            int[] values = {s.points, s.played, s.win, s.draw, s.loss, s.diff};
            for (int n = 0; n < values.length; n++) {
                String v = n == 5 && values[n] > 0 ? "+" + values[n] : String.valueOf(values[n]);
                Paint p = n == 0 ? strong : meta;
                p.setColor(on ? 0xFFFFFFFF : n == 0 ? ink : dim);
                c.drawText(v, x0 + right[n] * k - p.measureText(v), mid + Ui.halfCap(p), p);
            }
            strong.setTextSize(30 * k);
        }
    }


    private int moveRound(int dx) {
        Football.RoundSet set = football.rounds(tableComp);
        if (set == null || set.rounds.isEmpty() || dx == 0) return STAY;
        int to = Math.max(0, Math.min(set.rounds.size() - 1, roundShown + (dx > 0 ? 1 : -1)));
        if (to == roundShown) return STAY;
        roundShown = to;
        host.redraw();
        return MOVED;
    }

    /** A league's round: the games (with the score once played), the current round first; Left and Right go to the one before or after. */
    private void drawRound(Canvas c, float k, float night, RectF area, int ink, int dim) {
        fill.setColor(0x80000000);
        c.drawRect(0, 0, c.getWidth(), c.getHeight(), fill);
        Football.RoundSet set = football.rounds(tableComp);
        boolean ready = set != null && !set.rounds.isEmpty();
        if (ready && !roundOpened) {      // the first time: the round being played
            roundOpened = true;
            roundShown = set.current;
        }
        if (ready) roundShown = Math.max(0, Math.min(roundShown, set.rounds.size() - 1));
        List<Football.Game> games = ready ? set.rounds.get(roundShown) : null;
        RectF panel = pickPanel, row = pickLine;
        float w = 1300 * k;
        float rowH = ready ? Math.min(76 * k, (980 * k - 210 * k) / Math.max(1, games.size())) : 0;
        float h = ready ? Math.max(330 * k, 210 * k + rowH * games.size()) : 330 * k;
        panel.set(area.centerX() - w / 2, 540 * k - h / 2, area.centerX() + w / 2, 540 * k + h / 2);
        panel.offset(0, 10 * k);
        fill.setColor(0x66000000);
        c.drawRoundRect(panel, 26 * k, 26 * k, fill);
        panel.offset(0, -10 * k);
        fill.setColor(mix(0xFFF2F2F7, 0xFF2C2C2E, night));
        c.drawRoundRect(panel, 26 * k, 26 * k, fill);
        fill.setStyle(Paint.Style.STROKE);
        fill.setStrokeWidth(3 * k);
        fill.setColor(mix(0x40000000, 0x80FFFFFF, night));
        c.drawRoundRect(panel, 26 * k, 26 * k, fill);
        fill.setStyle(Paint.Style.FILL);
        float left = panel.left + 40 * k;
        title.setColor(ink);
        float titleW = Math.min(title.measureText(tableComp), w - 80 * k - (hasBothPhases() ? 430 : 0) * k);
        c.drawText(ellipsize(tableComp, title, titleW), left, panel.top + 62 * k, title);
        drawPhaseButtons(c, k, night, left + titleW + 28 * k, panel.top + 22 * k, ink, dim);
        meta.setColor(dim);
        if (!ready) {
            String s = set == null ? "Carregando a rodada…" : "Sem jogos por perto nesta competição.";
            c.drawText(s, panel.centerX() - meta.measureText(s) / 2, panel.centerY(), meta);
            String back = "Voltar fecha";
            c.drawText(back, panel.centerX() - meta.measureText(back) / 2, panel.bottom - 24 * k, meta);
            return;
        }
        SimpleDateFormat dayFmt = new SimpleDateFormat("EEE, d MMM", Ui.locale());
        dayFmt.setTimeZone(TimeZone.getTimeZone("America/Sao_Paulo"));
        SimpleDateFormat dayShort = new SimpleDateFormat("d MMM", Ui.locale());
        dayShort.setTimeZone(TimeZone.getTimeZone("America/Sao_Paulo"));
        String kind = roundShown == set.current ? "atual" : roundShown == set.current + 1 ? "próxima" : roundShown == set.current - 1 ? "anterior" : "";
        String number = football.roundLabel(tableComp, set, roundShown);
        String head = (roundShown > 0 ? "◀  " : "") + (number.isEmpty() ? "Rodada" : number) + (kind.isEmpty() ? "" : " · " + kind)
                + (roundShown + 1 < set.rounds.size() ? "  ▶" : "");
        // The focused row: a blue pill, so it is clear Left and Right change the round
        float headW = strong.measureText(head);
        if (!onPhase) {
            fill.setColor(0xFF0A84FF);
            row.set(left - 18 * k, panel.top + 112 * k - 38 * k, left + headW + 18 * k, panel.top + 112 * k + 16 * k);
            c.drawRoundRect(row, 27 * k, 27 * k, fill);
        }
        strong.setColor(onPhase ? ink : 0xFFFFFFFF);
        c.drawText(head, left, panel.top + 112 * k, strong);
        strong.setColor(ink);
        long first = games.get(0).start, last = games.get(games.size() - 1).start;
        String span = dayShort.format(first) + (dayShort.format(first).equals(dayShort.format(last)) ? "" : " a " + dayShort.format(last));
        c.drawText(span, panel.right - 40 * k - meta.measureText(span), panel.top + 112 * k, meta);
        float top = panel.top + 140 * k, mid = panel.centerX() + 60 * k;
        for (int i = 0; i < games.size(); i++) {
            Football.Game g = games.get(i);
            float y = top + i * rowH, cy = y + rowH / 2;
            if (i % 2 == 0) {
                fill.setColor(mix(0x0F000000, 0x14FFFFFF, night));
                row.set(panel.left + 24 * k, y + 2 * k, panel.right - 24 * k, y + rowH - 2 * k);
                c.drawRoundRect(row, 12 * k, 12 * k, fill);
            }
            strong.setTextSize(24 * k);
            strong.setColor(ink);
            c.drawText(dayFmt.format(g.start), left, cy - 2 * k, strong);
            boolean played = g.status == Football.FINISHED || g.status == Football.LIVE;
            String sub = g.status == Football.LIVE ? (g.minute.isEmpty() ? "Ao vivo" : g.minute) : g.status == Football.FINISHED ? "Encerrado" : g.time;
            meta.setColor(g.status == Football.LIVE ? 0xFF0A84FF : dim);
            c.drawText(sub, left, cy + 28 * k, meta);
            strong.setTextSize(28 * k);
            strong.setColor(ink);
            String home = ellipsize(g.home, strong, 330 * k), away = ellipsize(g.away, strong, 330 * k);
            String score = played && g.homeGoals >= 0 && g.awayGoals >= 0 ? g.homeGoals + "  ×  " + g.awayGoals : "×";
            float half = strong.measureText("0  ×  0") / 2;     // the same width in every row, played or not
            c.drawText(score, mid - strong.measureText(score) / 2, cy + Ui.halfCap(strong), strong);
            crest(c, mid - half - 44 * k, cy, 44 * k, g.homeLogo, Crests.SMALL);
            c.drawText(home, mid - half - 44 * k - 30 * k - strong.measureText(home), cy + Ui.halfCap(strong), strong);
            crest(c, mid + half + 44 * k, cy, 44 * k, g.awayLogo, Crests.SMALL);
            c.drawText(away, mid + half + 44 * k + 30 * k, cy + Ui.halfCap(strong), strong);
        }
        strong.setTextSize(30 * k);
        meta.setColor(dim);
        SimpleDateFormat f = new SimpleDateFormat("HH:mm", Locale.US);
        f.setTimeZone(TimeZone.getTimeZone("America/Sao_Paulo"));
        c.drawText("← → outras rodadas · ↑ fase · Voltar fecha", left, panel.bottom - 16 * k, meta);
        String updated = "Atualizada às " + f.format(set.at);
        c.drawText(updated, panel.right - 40 * k - meta.measureText(updated), panel.bottom - 16 * k, meta);
    }

    private int moveBracket(int dx, int dy) {
        Football.Bracket b = football.bracket(tableComp);
        if (b == null || b.rounds.isEmpty()) return STAY;
        if (dx != 0) {
            int to = Math.max(0, Math.min(b.rounds.size() - 1, bracketRound + (dx > 0 ? 1 : -1)));
            if (to == bracketRound) return STAY;
            bracketRound = to;
            tableFocus = 0;
            tableTop = 0;
            host.redraw();
            return MOVED;
        }
        int to = Math.max(0, Math.min(b.rounds.get(bracketRound).size() - 1, tableFocus + dy));
        if (to == tableFocus) return STAY;
        tableFocus = to;
        host.redraw();
        return MOVED;
    }

    /** A cup's bracket: one round at a time (Left and Right), its ties as cards, the club that goes through in bold. */
    private void drawBracket(Canvas c, float k, float night, RectF area, int ink, int dim) {
        fill.setColor(0x80000000);
        c.drawRect(0, 0, c.getWidth(), c.getHeight(), fill);
        Football.Bracket b = football.bracket(tableComp);
        RectF panel = pickPanel, card = pickLine;
        float w = 1300 * k;
        // As tall as the round on show needs (a final is one card, a round of 16 fills the screen)
        float need = 330 * k;
        if (b != null && !b.rounds.isEmpty()) {
            List<Football.Tie> round = b.rounds.get(Math.max(0, Math.min(bracketOpened ? bracketRound : b.current, b.rounds.size() - 1)));
            int games = 1;
            boolean won = false;
            for (Football.Tie t : round) {
                games = Math.max(games, t.games.size());
                won |= t.winner != 0;
            }
            need = (140 + 60) * k + round.size() * ((won ? 46 : 12) + 90 * games) * k;
        }
        float h = Math.max(330 * k, Math.min(980 * k, need));
        panel.set(area.centerX() - w / 2, 540 * k - h / 2, area.centerX() + w / 2, 540 * k + h / 2);
        panel.offset(0, 10 * k);
        fill.setColor(0x66000000);
        c.drawRoundRect(panel, 26 * k, 26 * k, fill);
        panel.offset(0, -10 * k);
        fill.setColor(mix(0xFFF2F2F7, 0xFF2C2C2E, night));
        c.drawRoundRect(panel, 26 * k, 26 * k, fill);
        fill.setStyle(Paint.Style.STROKE);
        fill.setStrokeWidth(3 * k);
        fill.setColor(mix(0x40000000, 0x80FFFFFF, night));
        c.drawRoundRect(panel, 26 * k, 26 * k, fill);
        fill.setStyle(Paint.Style.FILL);
        float left = panel.left + 40 * k;
        title.setColor(ink);
        float titleW = Math.min(title.measureText(tableComp), w - 80 * k - (hasBothPhases() ? 400 : 0) * k);
        c.drawText(ellipsize(tableComp, title, titleW), left, panel.top + 62 * k, title);
        drawPhaseButtons(c, k, night, left + titleW + 28 * k, panel.top + 22 * k, ink, dim);
        meta.setColor(dim);
        if (b == null || b.rounds.isEmpty()) {
            String s = b == null ? "Carregando o chaveamento…" : "Mata-mata ainda não definido nesta temporada.";
            c.drawText(s, panel.centerX() - meta.measureText(s) / 2, panel.centerY(), meta);
            String hint = "Voltar fecha";
            c.drawText(hint, panel.centerX() - meta.measureText(hint) / 2, panel.bottom - 24 * k, meta);
            return;
        }
        if (!bracketOpened) {      // the first time: the round being played
            bracketOpened = true;
            bracketRound = b.current;
            tableFocus = 0;
            tableTop = 0;
        }
        bracketRound = Math.max(0, Math.min(bracketRound, b.rounds.size() - 1));
        SimpleDateFormat f = new SimpleDateFormat("HH:mm", Locale.US);
        f.setTimeZone(TimeZone.getTimeZone("America/Sao_Paulo"));
        String updated = "Atualizado às " + f.format(b.at);
        c.drawText(updated, panel.right - 40 * k - meta.measureText(updated), panel.top + 112 * k, meta);
        List<Football.Tie> ties = b.rounds.get(bracketRound);
        String head = (bracketRound > 0 ? "◀  " : "") + b.names.get(bracketRound) + "  (" + (bracketRound + 1) + " de " + b.rounds.size() + ")"
                + (bracketRound + 1 < b.rounds.size() ? "  ▶" : "");
        strong.setColor(ink);
        c.drawText(head, left, panel.top + 112 * k, strong);
        int maxGames = 1;
        boolean anyWinner = false;
        for (Football.Tie t : ties) {
            maxGames = Math.max(maxGames, t.games.size());
            anyWinner |= t.winner != 0;
        }
        float cardH = ((anyWinner ? 46 : 12) + 90 * maxGames) * k, top = panel.top + 140 * k, room = panel.bottom - top - 60 * k;
        int visible = Math.max(2, (int) (room / cardH));
        tableFocus = Math.max(0, Math.min(tableFocus, ties.size() - 1));
        if (tableFocus < tableTop) tableTop = tableFocus;
        if (tableFocus >= tableTop + visible) tableTop = tableFocus - visible + 1;
        tableTop = Math.max(0, Math.min(tableTop, Math.max(0, ties.size() - visible)));
        float cx = panel.centerX();
        for (int i = tableTop; i < Math.min(ties.size(), tableTop + visible); i++) {
            Football.Tie t = ties.get(i);
            float y = top + (i - tableTop) * cardH;
            boolean on = i == tableFocus && !onPhase;
            card.set(panel.left + 24 * k, y + 4 * k, panel.right - (bracketRound + 1 < b.rounds.size() ? 100 : 24) * k, y + cardH - 6 * k);
            fill.setColor(on ? 0xFF0A84FF : mix(0xFFFFFFFF, 0xFF3A3A3C, night));
            c.drawRoundRect(card, 16 * k, 16 * k, fill);
            int text = on ? 0xFFFFFFFF : ink, soft = on ? 0xDDFFFFFF : dim;
            // The games side by side, the way a bracket sheet shows them: the date and time above, then
            // "Home crest score × score crest Away" (the penalties in parentheses beside the score)
            // The games one under the other, a horizontal rule between them: the date and time above, then
            // "Home crest score × score crest Away" (the penalties in parentheses beside the score)
            float block = 90 * k, mid = card.centerX();
            for (int g = 0; g < t.games.size(); g++) {
                Football.Leg lg = t.games.get(g);
                float gy = y + 8 * k + g * block;
                if (g > 0) {
                    fill.setColor(on ? 0x66FFFFFF : mix(0x26000000, 0x33FFFFFF, night));
                    c.drawRect(card.left + 24 * k, gy - 2 * k, card.right - 24 * k, gy, fill);
                }
                meta.setColor(soft);
                String when = lg.live ? "Ao vivo" : lg.when;
                c.drawText(when, mid - meta.measureText(when) / 2, gy + 26 * k, meta);
                float row = gy + 60 * k;
                crest(c, mid - 150 * k, row - 8 * k, 40 * k, lg.logoH, Crests.SMALL);
                crest(c, mid + 150 * k, row - 8 * k, 40 * k, lg.logoA, Crests.SMALL);
                name.setColor(text);
                drawTeamName(c, k, lg.home, mid - 182 * k, row + Ui.halfCap(name), 400 * k, true);
                drawTeamName(c, k, lg.away, mid + 182 * k, row + Ui.halfCap(name), 400 * k, false);
                String hs = lg.hs >= 0 ? String.valueOf(lg.hs) : "", as = lg.as >= 0 ? String.valueOf(lg.as) : "";
                String pens = lg.penH >= 0 ? "(" + lg.penH + " × " + lg.penA + ")" : "";
                big.setColor(text);
                float cross = 26 * k, gap = 12 * k;
                if (lg.played) {
                    float wpen = pens.isEmpty() ? 0 : meta.measureText(pens) + 2 * gap;
                    float total = big.measureText(hs) + gap + cross + gap + big.measureText(as) + wpen;
                    float sx = mid - total / 2;
                    c.drawText(hs, sx, row + Ui.halfCap(big), big);
                    sx += big.measureText(hs) + gap;
                    meta.setColor(soft);
                    c.drawText("×", sx, row + Ui.halfCap(meta), meta);
                    sx += cross + gap;
                    if (!pens.isEmpty()) {
                        meta.setColor(text);
                        c.drawText(pens, sx, row + Ui.halfCap(meta), meta);
                        sx += meta.measureText(pens) + 2 * gap;
                    }
                    c.drawText(as, sx, row + Ui.halfCap(big), big);
                } else {
                    meta.setColor(soft);
                    c.drawText("×", mid - meta.measureText("×") / 2, row + Ui.halfCap(meta), meta);
                }
            }
            if (t.winner != 0) {
                String advance = "▶ " + (t.winner == 1 ? t.teamA : t.teamB) + (Football.serieB(tableComp) ? " sobe para a Série A" : " avança");
                strong.setColor(text);
                strong.setTextSize(22 * k);
                c.drawText(advance, card.centerX() - strong.measureText(advance) / 2, y + cardH - 16 * k, strong);
                strong.setTextSize(30 * k);
            }
        }
        if (bracketRound + 1 < b.rounds.size()) {      // the brackets that join each pair of ties into the next round
            fill.setStyle(Paint.Style.STROKE);
            fill.setStrokeWidth(3 * k);
            fill.setColor(mix(0x55000000, 0x66FFFFFF, night));
            float bx = panel.right - 100 * k, stub = 34 * k;
            for (int i = tableTop; i < Math.min(ties.size(), tableTop + visible); i += 1) {
                if (i % 2 == 1 && i - 1 >= tableTop) continue;      // drawn with its pair
                float y1 = top + (i - tableTop) * cardH + cardH / 2 - 1 * k;
                boolean pair = i % 2 == 0 && i + 1 < Math.min(ties.size(), tableTop + visible);
                float y2 = pair ? top + (i + 1 - tableTop) * cardH + cardH / 2 - 1 * k : y1;
                c.drawLine(bx, y1, bx + stub, y1, fill);
                if (pair) {
                    c.drawLine(bx + stub, y1, bx + stub, y2, fill);
                    c.drawLine(bx, y2, bx + stub, y2, fill);
                    c.drawLine(bx + stub, (y1 + y2) / 2, bx + stub * 2 - 8 * k, (y1 + y2) / 2, fill);
                }
            }
            fill.setStyle(Paint.Style.FILL);
        }
        if (ties.size() > visible) {
            meta.setColor(dim);
            String more = (tableTop > 0 ? "↑ " : "") + (tableTop + visible < ties.size() ? "↓" : "");
            c.drawText(more, panel.right - 40 * k - meta.measureText(more), panel.bottom - 24 * k, meta);
        }
        meta.setColor(dim);
        c.drawText("↑ ↓ confrontos · ← → fases" + (hasBothPhases() ? " · ↑ fase" : "") + " · Voltar fecha", panel.left + 40 * k, panel.bottom - 24 * k, meta);
    }

    // MARK: - Search by club

    private void openSearch() {
        searching = true;
        clubFilter = "";
        onClubs = false;
        inResults = false;
        keyFocus = 0;
        yearsTouched = false;
        openSearchYears.clear();
        if (histSearch) loadAllYears();
        runSearch();
        host.redraw();
    }

    /**
     * Flamengo's history search covers every year, not only the ones already opened: the years still missing are fetched in the
     * background, one after the other, and the results fill in as each lands.
     */
    private void loadAllYears() {
        for (int year = Football.thisSeason(); year >= Football.FIRST_SEASON; year--) {
            if (!football.seasonNeeded(year)) continue;
            football.loadSeason(year, new Runnable() {
                @Override public void run() {
                    if (!searching || !histSearch) return;
                    boolean in = inResults;
                    int focus = resultFocus, top = resultTop;
                    runSearch();
                    if (in && !searchLines.isEmpty()) {      // the person is looking at the results: keep the place
                        inResults = true;
                        resultFocus = Math.min(focus, searchLines.size() - 1);
                        resultTop = Math.min(top, resultFocus);
                    }
                    host.redraw();
                }
            });
        }
    }

    /** How many of Flamengo's years are still being fetched (for the search's note). */
    private int yearsLoading() {
        int n = 0;
        for (int year = Football.thisSeason(); year >= Football.FIRST_SEASON; year--) if (football.seasonBusy(year)) n++;     // queued years count as busy too
        return n;
    }

    private static char keyChar(int key) {
        return (char) ('A' + key);
    }

    private void pressSearch() {
        if (inResults && onClubs) {
            if (clubFocus > 0 && clubFocus <= clubs.size()) toggleFavorite(clubs.get(clubFocus - 1));
            host.redraw();
            return;
        }
        if (inResults) {
            if (resultFocus >= 0 && resultFocus < searchLines.size()) {
                Object line = searchLines.get(resultFocus);
                if (line instanceof String) toggleYear((String) line);
                else openChannel((Football.Game) line);
                host.redraw();
            }
            return;
        }
        if (keyFocus < 26) {
            if (query.length() < 24) query += keyChar(keyFocus);
        } else if (keyFocus == KEY_SPACE) {
            if (!query.isEmpty() && !query.endsWith(" ") && query.length() < 24) query += " ";
        } else if (keyFocus == KEY_DELETE) {
            if (!query.isEmpty()) query = query.substring(0, query.length() - 1);
        } else if (keyFocus == KEY_CLEAR) {
            query = "";
        }
        yearsTouched = false;      // a new text: the latest year is the one open again
        clubFilter = "";
        runSearch();
        host.redraw();
    }

    /** A group's title in the club search's results: not a place the focus stops. */
    private static final class Heading {
        final String text;
        Heading(String text) { this.text = text; }
    }

    /** The clubs the name matches, as buttons in a row: "Todos" and each one; the one picked is blue. */
    private void drawClubs(Canvas c, float k, float night, float x, float y, float width, int ink, int dim) {
        RectF pill = pickLine;
        float gap = 10 * k, h = 52 * k, cx = x;
        // As many as fit, the window sliding with the focus
        int first = Math.max(0, Math.min(clubFocus, clubs.size()) - 1);
        float used = 0;
        for (int i = 0; i <= clubs.size(); i++) {
            String label = i == 0 ? "Todos" : (isFavorite(clubs.get(i - 1)) ? "★ " : "") + clubs.get(i - 1);
            float w = meta.measureText(label) + 40 * k;
            if (i < first) continue;
            if (used + w > width - 40 * k && i > clubFocus) {
                meta.setColor(dim);
                c.drawText("›", x + width - 24 * k, y + h / 2 + Ui.halfCap(meta), meta);
                break;
            }
            boolean picked = (i == 0 && clubFilter.isEmpty()) || (i > 0 && clubs.get(i - 1).equals(clubFilter));
            boolean on = onClubs && i == clubFocus;
            pill.set(cx + used, y, cx + used + w, y + h);
            fill.setColor(on ? 0xFF0A84FF : picked ? mix(0x330A84FF, 0x660A84FF, night) : mix(0xFFE5E5EA, 0xFF48484A, night));
            c.drawRoundRect(pill, h / 2, h / 2, fill);
            meta.setColor(on ? 0xFFFFFFFF : picked ? mix(0xFF0A6FDB, 0xFF6CB4FF, night) : ink);
            c.drawText(label, pill.left + 20 * k, pill.centerY() + Ui.halfCap(meta), meta);
            used += w + gap;
        }
    }

    private int moveSearch(int dx, int dy) {
        if (inResults && onClubs) {
            if (dx != 0) {
                int to = clubFocus + (dx > 0 ? 1 : -1);
                if (to < 0) {      // Left past the first: back to the keyboard
                    onClubs = false;
                    inResults = false;
                    host.redraw();
                    return MOVED;
                }
                if (to > clubs.size()) return STAY;
                clubFocus = to;
                clubFilter = to == 0 ? "" : clubs.get(to - 1);
                runSearch();
                onClubs = true;
                host.redraw();
                return MOVED;
            }
            if (dy > 0) {
                onClubs = false;
                host.redraw();
                return MOVED;
            }
            return STAY;
        }
        if (inResults) {
            if (dy < 0 && clubs.size() > 1 && !found.isEmpty()) {
                int firstGame = 0;
                while (firstGame < searchLines.size() && searchLines.get(firstGame) instanceof Heading) firstGame++;
                if (resultFocus <= firstGame) {      // up from the first game: the clubs
                    onClubs = true;
                    host.redraw();
                    return MOVED;
                }
            }
            if (dx < 0) {
                inResults = false;
            } else {
                int next = Math.max(0, Math.min(searchLines.size() - 1, resultFocus + dy));
                while (dy != 0 && next > 0 && next < searchLines.size() - 1 && searchLines.get(next) instanceof Heading) next += dy;
                if (searchLines.get(next) instanceof Heading) return STAY;
                if (dy == 0 || next == resultFocus) return STAY;
                resultFocus = next;
            }
            host.redraw();
            return MOVED;
        }
        int col = keyFocus % KEY_COLS, row = keyFocus / KEY_COLS;
        if (dx > 0 && (col == KEY_COLS - 1 || keyFocus == KEY_COUNT - 1)) {
            if (found.isEmpty()) return STAY;
            inResults = true;
            host.redraw();
            return MOVED;
        }
        int next = keyFocus + dx + dy * KEY_COLS;
        if ((dx < 0 && col == 0) || next < 0 || next >= KEY_COUNT) return STAY;
        keyFocus = next;
        host.redraw();
        return MOVED;
    }

    /** The games of the clubs whose name starts with each word typed: live first, the next ones soonest first, then the results latest first. */
    private void runSearch() {
        found.clear();
        resultFocus = 0;
        resultTop = 0;
        String q = Football.plain(query).trim();
        if (q.isEmpty()) return;
        String[] words = q.split(" ");
        if (histSearch) {       // Flamengo's years already loaded: the club, the championship or the year
            for (int year = Football.thisSeason(); year >= Football.FIRST_SEASON; year--) {
                List<Football.Game> list = football.season(year);
                if (list == null) continue;
                for (Football.Game g : list) {
                    if (nameMatches(Football.plain(g.home + " " + g.away + " " + g.competition + " " + g.date.substring(0, Math.min(4, g.date.length()))), words)) found.add(g);
                }
            }
        } else {
            for (Football.Game g : football.games()) {
                if (nameMatches(Football.plain(g.home), words) || nameMatches(Football.plain(g.away), words)) found.add(g);
            }
        }
        Collections.sort(found, new Comparator<Football.Game>() {
            @Override public int compare(Football.Game a, Football.Game b) {
                int ra = rank(a), rb = rank(b);
                if (ra != rb) return Integer.compare(ra, rb);
                if (!histSearch) {      // grouped by day, then by competition, then by kickoff
                    int d = ra == 2 ? b.date.compareTo(a.date) : a.date.compareTo(b.date);
                    if (d != 0 && ra != 0) return d;
                    d = Integer.compare(Football.order(a.competition), Football.order(b.competition));
                    if (d != 0) return d;
                    d = a.competition.compareToIgnoreCase(b.competition);
                    if (d != 0) return d;
                    return ra == 2 ? Long.compare(b.start, a.start) : Long.compare(a.start, b.start);
                }
                return ra == 2 ? Long.compare(b.start, a.start) : Long.compare(a.start, b.start);
            }
            private int rank(Football.Game g) {
                return g.status == Football.LIVE ? 0 : g.status == Football.FINISHED ? 2 : 1;
            }
        });
        narrowToClub(words);
        while (!histSearch && found.size() > RESULT_MAX) found.remove(found.size() - 1);     // the history lists them all, a year at a time
        buildSearchLines();
    }

    /**
     * The clubs among the matches whose name starts with the typed words (a row of buttons when there is more than one), and
     * the games narrowed to the one picked there.
     */
    private void narrowToClub(String[] words) {
        java.util.Map<String, Integer> count = new java.util.HashMap<>();
        for (Football.Game g : found) {
            if (nameMatches(Football.plain(g.home), words)) count.put(g.home, count.containsKey(g.home) ? count.get(g.home) + 1 : 1);
            if (nameMatches(Football.plain(g.away), words)) count.put(g.away, count.containsKey(g.away) ? count.get(g.away) + 1 : 1);
        }
        clubs.clear();
        clubs.addAll(count.keySet());
        final java.util.Map<String, Integer> n = count;
        Collections.sort(clubs, new Comparator<String>() {
            @Override public int compare(String a, String b) {
                int o = Integer.compare(a.length(), b.length());     // the plain name first, then its variants
                return o != 0 ? o : a.compareToIgnoreCase(b);
            }
        });
        if (clubs.size() < 2 || !clubs.contains(clubFilter)) clubFilter = "";
        clubFocus = clubFilter.isEmpty() ? 0 : clubs.indexOf(clubFilter) + 1;
        if (clubFilter.isEmpty()) return;
        for (java.util.Iterator<Football.Game> it = found.iterator(); it.hasNext(); ) {
            Football.Game g = it.next();
            if (!g.home.equals(clubFilter) && !g.away.equals(clubFilter)) it.remove();
        }
    }

    /** The year of a game ("2026"). */
    private static String yearOf(Football.Game g) {
        return g.date.substring(0, Math.min(4, g.date.length()));
    }

    /** The results list: in the history search a heading for each year, with its games under it when the year is open. */
    private void buildSearchLines() {
        searchLines.clear();
        if (!histSearch) {      // a heading each time the day or the competition changes ("Hoje  01/11  ·  Campeonato Inglês")
            String last = null;
            for (Football.Game g : found) {
                String head = (g.status == Football.LIVE ? "Ao vivo" : dayTitle(g.date)) + "  ·  " + g.competition;
                if (!head.equals(last)) {
                    searchLines.add(new Heading(head));
                    last = head;
                }
                searchLines.add(g);
            }
            for (int i = 0; i < searchLines.size(); i++) {
                if (!(searchLines.get(i) instanceof Heading)) {
                    resultFocus = i;
                    break;
                }
            }
            return;
        }
        String latest = found.isEmpty() ? "" : yearOf(found.get(0));
        String year = null;
        for (Football.Game g : found) {
            String y = yearOf(g);
            if (!y.equals(year)) {
                year = y;
                searchLines.add(y);
            }
            boolean open = yearsTouched ? openSearchYears.contains(y) : y.equals(latest);
            if (open) searchLines.add(g);
        }
    }

    private int yearCount(String year) {
        int n = 0;
        for (Football.Game g : found) if (yearOf(g).equals(year)) n++;
        return n;
    }

    /** OK on a year's heading: opens or closes it (the first touch also fixes which years the default had open). */
    private void toggleYear(String year) {
        if (!yearsTouched) {
            yearsTouched = true;
            openSearchYears.clear();
            if (!found.isEmpty()) openSearchYears.add(yearOf(found.get(0)));
        }
        if (!openSearchYears.remove(year)) openSearchYears.add(year);
        buildSearchLines();
        for (int i = 0; i < searchLines.size(); i++) if (year.equals(searchLines.get(i))) resultFocus = i;     // the focus stays on the heading
    }

    private static boolean nameMatches(String name, String[] words) {
        for (String w : words) if (!name.contains(" " + w)) return false;
        return true;
    }

    /**
     * A finished game has nothing to open. One way to watch opens at once; more than one asks which. A free-to-air channel
     * that airs only in other states (Globo SP, say) isn't offered in the viewer's.
     */
    private void openChannel(final Football.Game g) {
        if (g.status == Football.FINISHED) {      // over: its highlights on YouTube
            host.toast("Procurando os melhores momentos…");
            football.findHighlights(g, new Football.Found() {
                @Override public void onUrl(String url) {
                    // The best video when one passes the checks; else the search, for the person to choose
                    Football.Channel target = url != null ? Football.video(url) : Football.searchHighlights(g);
                    if (!openOne(target)) host.toast("O app do YouTube não está instalado.");
                }
            });
            return;
        }
        List<Football.Channel> usable = new ArrayList<>();
        Football.Channel elsewhere = null;
        for (Football.Channel c : Football.channels(g)) {
            if (c.unavailable) {
                if (elsewhere == null) elsewhere = c;
                continue;
            }
            if (c.kind == Football.Channel.OTHER) continue;
            if (c.kind != Football.Channel.OPEN_TV && c.kind != Football.Channel.CLARO) {
                boolean installed = false;
                for (String pkg : c.packages) installed |= host.installed(pkg);
                if (!installed) continue;
            }
            usable.add(c);
            // A Claro channel twice: on the Claro box (HDMI, its number typed on its remote) and in the Claro tv+ app
            // (it tunes by itself, about 1.6 s ahead of the box, but takes about 15 s to open)
            if (c.kind == Football.Channel.CLARO && host.installed(Recs.CLARO_TV)) {
                Football.Channel inApp = new Football.Channel(c.name, c.kind, c.packages, c.uri);
                inApp.app = true;
                inApp.home = c.home;
                inApp.away = c.away;
                usable.add(inApp);
            }
        }
        if (usable.isEmpty()) {
            if (g.broadcast.isEmpty()) host.toast("Sem transmissão informada para este jogo.");
            else if (elsewhere != null) host.toast("Passa na Globo " + elsewhere.note + ": não na sua praça (" + Football.userState() + ").");
            else host.toast("Transmissão: " + g.broadcast + ". Nenhum app instalado abre este canal.");
            return;
        }
        if (usable.size() == 1) {
            if (!openOne(usable.get(0))) host.toast("Não consegui abrir " + usable.get(0).name + ".");
            return;
        }
        options.clear();
        options.addAll(usable);
        optionIcons.clear();
        anyIcon = false;
        for (Football.Channel c : usable) {
            String pkg = iconApp(c);
            optionIcons.add(pkg);
            anyIcon |= pkg != null;
        }
        choiceGame = g;
        blockedNote = elsewhere == null ? "" : "Globo " + elsewhere.note + ": não passa na sua praça.";
        choiceFocus = 0;
        choiceTop = 0;
        choosing = true;
        host.redraw();
    }

    private boolean openOne(final Football.Channel c) {
        if (c.kind == Football.Channel.OPEN_TV) return host.openLiveTv(c.name);
        if (c.kind == Football.Channel.CLARO && host.openClaro(c.name, c.app, c.home, c.away)) return true;
        if (c.kind == Football.Channel.YOUTUBE && c.fallback != null && c.uri != null && c.uri.contains("watch?v=")) {
            // futnatv.net's video, checked first: a private or removed one gives way to a search for the game live
            boolean any = false;
            for (String pkg : c.packages) any |= host.installed(pkg);
            if (!any) return false;
            football.liveVideo(c, new Football.Found() {
                @Override public void onUrl(String url) {
                    if (!openUri(c, url)) host.toast("Não consegui abrir " + c.name + ".");
                }
            });
            return true;
        }
        return openUri(c, c.uri);
    }

    private boolean openUri(Football.Channel c, String uri) {
        for (String pkg : c.packages) {
            if (!host.installed(pkg)) continue;
            if (host.open(pkg, uri, c.name)) return true;
        }
        return false;
    }

    // MARK: - Picker (which competitions)

    private void openPicker() {
        pickList.clear();
        pickSet.clear();
        pickList.addAll(football.competitions());
        Collections.sort(pickList, new Comparator<String>() {      // the ones that came after the first look go first, newest on top
            @Override public int compare(String a, String b) {
                String x = Football.firstSeen(a), y = Football.firstSeen(b);
                if (x == null && y == null) return 0;
                if (x == null) return 1;
                if (y == null) return -1;
                return y.compareTo(x);
            }
        });
        for (String c : pickList) if (Football.selected(c)) pickSet.add(c);
        pickFocus = 0;
        pickScroll.snap(0);
        picker = true;
        host.redraw();
    }

    private int movePicker(int dy) {
        int n = pickList.size() + 2;
        int next = Math.max(0, Math.min(n - 1, pickFocus + dy));
        if (next == pickFocus) return STAY;
        pickFocus = next;
        if (pickFocus < pickScroll.target) pickScroll.target = pickFocus;
        else if (pickFocus > pickScroll.target + PICK_VISIBLE - 1) pickScroll.target = pickFocus - PICK_VISIBLE + 1;
        host.redraw();
        return MOVED;
    }

    private void togglePick() {
        if (pickFocus == 0) {          // all, or none when all are on
            if (pickSet.size() == pickList.size()) pickSet.clear(); else pickSet.addAll(pickList);
        } else if (pickFocus == 1) {   // back to the recommended ones
            pickSet.clear();
            for (String c : pickList) if (Football.defaultLeague(c)) pickSet.add(c);
        } else {
            String c = pickList.get(pickFocus - 2);
            if (!pickSet.remove(c)) pickSet.add(c);
        }
        Map<String, Boolean> picks = new HashMap<>();
        for (String c : pickList) picks.put(c, pickSet.contains(c));
        Football.choose(picks);
        host.redraw();
    }

    // MARK: - Flamengo's calendar

    private List<Football.Game> teamGames() {
        List<Football.Game> out = new ArrayList<>(football.history());
        List<Football.Game> listed = new ArrayList<>();
        for (Football.Game g : football.games()) {
            if (!g.flamengo() || !Football.proGame(g)) continue;
            // a result the list has without its score yet, while the kept copy has it: the kept one stays alone
            boolean kept = false;
            if (g.status == Football.FINISHED && g.homeGoals < 0) for (Football.Game h : out) kept |= Math.abs(h.start - g.start) < 4 * 3_600_000L;
            if (!kept) listed.add(g);
        }
        out.addAll(listed);
        for (Football.Game f : football.fixtures()) {      // ESPN's calendar adds the games no channel guide lists yet
            boolean known = false;
            for (Football.Game g : listed) known |= Math.abs(g.start - f.start) < 4 * 3_600_000L;
            if (!known) out.add(f);
        }
        Collections.sort(out, new Comparator<Football.Game>() {
            @Override public int compare(Football.Game a, Football.Game b) { return Long.compare(a.start, b.start); }
        });
        return out;
    }

    private void openCalendar() {
        cal.clear();
        cal.addAll(teamGames());
        calFocus = Math.max(0, cal.size() - 1);
        for (int i = 0; i < cal.size(); i++) {
            if (cal.get(i).status != Football.FINISHED) {
                calFocus = i;
                break;
            }
        }
        calScroll.snap(Math.max(0, Math.min(calFocus - 1, cal.size() - CAL_VISIBLE)));
        calendar = true;
        host.redraw();
    }

    private int moveCalendar(int dy) {
        int next = Math.max(0, Math.min(cal.size() - 1, calFocus + dy));
        if (next == calFocus) return STAY;
        calFocus = next;
        marqueeT = 0;
        if (calFocus < calScroll.target) calScroll.target = calFocus;
        else if (calFocus > calScroll.target + CAL_VISIBLE - 1) calScroll.target = calFocus - CAL_VISIBLE + 1;
        host.redraw();
        return MOVED;
    }

    // MARK: - Flamengo's history by year

    private void openHistory() {
        hist = true;
        openYears.add(Football.thisSeason());
        loadOpenYears();
        buildHistory(null);
        hFocus = 0;
        histScroll.snap(0);
        host.redraw();
    }

    /** Fetches the years that are open and not on hand (one at a time in the background); each redraws when it lands. */
    private void loadOpenYears() {
        for (final int year : openYears) {
            if (!football.seasonNeeded(year)) continue;
            football.loadSeason(year, new Runnable() {
                @Override public void run() {
                    if (!hist) return;
                    HRow now = hFocus >= 0 && hFocus < hrows.size() ? hrows.get(hFocus) : null;
                    buildHistory(now);
                    host.redraw();
                }
            });
        }
    }

    /** The rows: each year, and under an open one its championships (latest first) with their games, latest first. */
    private void buildHistory(HRow keep) {
        int keepYear = keep == null ? -1 : keep.year, keepType = keep == null ? -1 : keep.type;
        Football.Game keepGame = keep == null ? null : keep.game;
        hrows.clear();
        float y = 0;
        for (int year = Football.thisSeason(); year >= Football.FIRST_SEASON; year--) {
            HRow r = new HRow();
            r.type = H_YEAR;
            r.year = year;
            List<Football.Game> games = football.season(year);
            r.count = games == null ? -1 : games.size();
            r.top = y;
            r.height = H_YEAR_H;
            y += r.height;
            hrows.add(r);
            if (!openYears.contains(year) || games == null) continue;
            List<String> comps = new ArrayList<>();
            for (Football.Game g : games) if (!comps.contains(g.competition)) comps.add(g.competition);   // latest game first, so the latest championship first
            for (String comp : comps) {
                int n = 0;
                for (Football.Game g : games) if (g.competition.equals(comp)) n++;
                HRow head = new HRow();
                head.type = H_COMP;
                head.year = year;
                head.text = comp;
                head.count = n;
                head.top = y;
                head.height = H_COMP_H;
                y += head.height;
                hrows.add(head);
                for (Football.Game g : games) {
                    if (!g.competition.equals(comp)) continue;
                    HRow row = new HRow();
                    row.type = H_GAME;
                    row.year = year;
                    row.game = g;
                    row.top = y;
                    row.height = H_GAME_H;
                    y += row.height;
                    hrows.add(row);
                }
            }
        }
        hFocus = Math.min(hFocus, hrows.size() - 1);
        for (int i = 0; i < hrows.size(); i++) {      // the focus stays on the same row when rows are added above or below
            HRow r = hrows.get(i);
            if (keepType == r.type && keepYear == r.year && r.game == keepGame) hFocus = i;
        }
    }

    private int moveHistory(int dx, int dy) {
        if (dx < 0 || dy == 0) return STAY;
        int next = hFocus + dy;
        while (next >= 0 && next < hrows.size() && hrows.get(next).type == H_COMP) next += dy;
        if (next < -1 || next >= hrows.size()) return STAY;
        hFocus = next;
        marqueeT = 0;
        if (hFocus >= 0) {
            HRow r = hrows.get(hFocus);
            float top = r.top, bottom = r.top + r.height;
            if (r.type == H_GAME) top -= H_COMP_H;      // the championship's heading shows above its first game
            if (top < histScroll.target) histScroll.target = Math.max(0, top);
            else if (bottom > histScroll.target + histViewH) histScroll.target = bottom - histViewH;
        } else {
            histScroll.target = 0;
        }
        host.redraw();
        return MOVED;
    }

    private void pressHistory() {
        if (hFocus < 0) {
            histSearch = true;
            openSearch();
            return;
        }
        if (hFocus >= hrows.size()) return;
        HRow r = hrows.get(hFocus);
        if (r.type == H_GAME) {
            openChannel(r.game);
        } else if (r.type == H_YEAR) {
            if (!openYears.remove(r.year)) openYears.add(r.year);
            loadOpenYears();
            buildHistory(r);
            host.redraw();
        }
    }

    // MARK: - Drawing

    private static int mix(int a, int b, float f) {
        int ar = (a >> 16) & 255, ag = (a >> 8) & 255, ab = a & 255, aa = a >>> 24;
        int br = (b >> 16) & 255, bg = (b >> 8) & 255, bb = b & 255, ba = b >>> 24;
        return (Math.round(aa + (ba - aa) * f) << 24) | (Math.round(ar + (br - ar) * f) << 16)
                | (Math.round(ag + (bg - ag) * f) << 8) | Math.round(ab + (bb - ab) * f);
    }

    private void paints(float k) {
        if (strong != null && paintsFor == k) return;
        paintsFor = k;
        strong = Ui.text(Ui.semibold, 30 * k, INK);
        name = Ui.text(Ui.semibold, 30 * k, INK);
        meta = Ui.text(Ui.medium, 22 * k, DIM);
        big = Ui.text(Ui.semibold, 38 * k, INK);
        cross = Ui.text(Ui.light, 30 * k, DIM);
        channel = Ui.text(Ui.regular, 30 * k, INK);
        header = Ui.text(Ui.semibold, 28 * k, INK);
        comp = Ui.text(Ui.semibold, 25 * k, DIM);
        title = Ui.text(Ui.semibold, 44 * k, INK);
        goalText = Ui.text(Ui.medium, 22 * k, DIM);
    }

    private String ellipsize(String s, Paint p, float width) {
        fit.set(p);
        return TextUtils.ellipsize(s, fit, width, TextUtils.TruncateAt.END).toString();
    }

    /** `area` is where the panel goes (x from the margin to the right edge; y from the top of the cards to above the shelf). */
    void draw(Canvas c, float k, float night, RectF area, boolean active) {
        paints(k);
        viewH = area.height() / k;
        this.active = active;
        darkMode = night > 0.5f;
        int ink = mix(INK, WHITE, night), dim = mix(DIM, 0xFF98989D, night);
        if (team) {
            drawTeam(c, k, night, area, ink, dim);
            return;
        }
        int layer = c.saveLayer(area.left - EDGE * k, area.top - EDGE * k, area.right + EDGE * k, area.bottom + EDGE * k, null);
        c.clipRect(area.left - EDGE * k, area.top - EDGE * k, area.right + EDGE * k, area.bottom + EDGE * k);
        float shift = scroll.value;
        for (int i = 0; i < rows.size(); i++) {
            Row r = rows.get(i);
            float y = area.top + (r.top - shift) * k;
            if (y + r.height * k < area.top - EDGE * k || y > area.bottom + EDGE * k) continue;
            drawRow(c, k, r, active && i == focus && !picker && !searching, area.left, y, ink, dim, night);
        }
        // The cut-off bottom fades out toward the apps, only when a row is cut by more than half
        boolean cutHard = false;
        for (Row r : rows) {
            float top = area.top + (r.top - shift) * k, bottom = top + r.height * k;
            if (top < area.bottom && bottom > area.bottom && (bottom - area.bottom) > 0.5f * r.height * k) cutHard = true;
        }
        float fadeH = cutHard ? 90 * k : 0;
        boolean cutTop = false;      // the same at the top, when the list is scrolled
        for (Row r : rows) {
            float top = area.top + (r.top - shift) * k, bottom = top + r.height * k;
            if (top < area.top && bottom > area.top && (area.top - top) > 0.5f * r.height * k) cutTop = true;
        }
        if (fadeH > 0 && (fadeShader == null || fadeAt != area.bottom)) {
            fadeAt = area.bottom;
            fadeShader = new LinearGradient(0, area.bottom - fadeH, 0, area.bottom, 0x00000000, 0xFF000000, Shader.TileMode.CLAMP);
            fadePaint.setShader(fadeShader);
            fadePaint.setXfermode(new android.graphics.PorterDuffXfermode(android.graphics.PorterDuff.Mode.DST_OUT));
        }
        if (cutTop) {
            if (fadeTopShader == null || fadeTopAt != area.top) {
                fadeTopAt = area.top;
                fadeTopShader = new LinearGradient(0, area.top, 0, area.top + 90 * k, 0xFF000000, 0x00000000, Shader.TileMode.CLAMP);
                fadeTopPaint.setShader(fadeTopShader);
                fadeTopPaint.setXfermode(new android.graphics.PorterDuffXfermode(android.graphics.PorterDuff.Mode.DST_OUT));
            }
            c.drawRect(area.left - EDGE * k, area.top - EDGE * k, area.right + EDGE * k, area.top + 90 * k, fadeTopPaint);
        }
        if (fadeH > 0) c.drawRect(area.left - EDGE * k, area.bottom - fadeH, area.right + EDGE * k, area.bottom + EDGE * k, fadePaint);
        c.restoreToCount(layer);
        if (menu) drawMenu(c, k, night, area, ink, dim);
        if (picker) drawPicker(c, k, night, area, ink, dim);
        if (searching) drawSearch(c, k, night, area, ink, dim);
        if (choosing) drawChooser(c, k, night, area, ink, dim);
    }

    boolean tableOpen() {
        return table && !team;
    }

    /** The table, on a layer of its own over the whole screen (HomeView blurs what is under it). */
    void drawOverlay(Canvas c, float k, float night, RectF area) {
        if (!tableOpen()) return;
        paints(k);
        crestsMissing = false;
        drawTable(c, k, night, area, mix(INK, WHITE, night), mix(DIM, 0xFF98989D, night));
        if (crestsMissing) {      // the crests are still loading: the layer is drawn again shortly
            tableTick.removeCallbacks(tableRedraw);
            tableTick.postDelayed(tableRedraw, 500);
        }
    }

    private boolean crestsMissing;
    private final Runnable tableRedraw = new Runnable() {
        @Override public void run() { if (table) host.redraw(); }
    };

    /** "Buscar clube": the name being typed, a letter keyboard, and the club's games beside it. */
    private void drawSearch(Canvas c, float k, float night, RectF area, int ink, int dim) {
        RectF panel = pickPanel, cell = pickLine;
        float w = 1700 * k, h = area.height() + 8 * k;
        panel.set(area.centerX() - w / 2, area.top - 6 * k, area.centerX() + w / 2, area.top - 6 * k + h);
        fill.setColor(0x99000000);
        c.drawRect(area.left - EDGE * k, area.top - EDGE * k, area.right + EDGE * k, area.bottom + EDGE * k, fill);
        fill.setColor(mix(0xFFF2F2F7, 0xFF2C2C2E, night));
        c.drawRoundRect(panel, 26 * k, 26 * k, fill);
        fill.setStyle(Paint.Style.STROKE);
        fill.setStrokeWidth(3 * k);
        fill.setColor(mix(0x40000000, 0x80FFFFFF, night));
        c.drawRoundRect(panel, 26 * k, 26 * k, fill);
        fill.setStyle(Paint.Style.FILL);
        // The name being typed
        float left = panel.left + 40 * k, boxW = 640 * k;
        cell.set(left, panel.top + 28 * k, left + boxW, panel.top + 104 * k);
        fill.setColor(mix(0xFFFFFFFF, 0xFF1C1C1E, night));
        c.drawRoundRect(cell, 16 * k, 16 * k, fill);
        header.setColor(query.isEmpty() ? dim : ink);
        String shown = query.isEmpty() ? "Digite o nome do clube" : query + (inResults ? "" : "▏");
        c.drawText(ellipsize(shown, header, boxW - 40 * k), left + 20 * k, cell.centerY() + Ui.halfCap(header), header);
        // The keys: A to Z, then space, delete and clear
        float keyW = 96 * k, keyH = 64 * k, gap = 8 * k, top = panel.top + 126 * k;
        String[] extra = {"espaço", "apagar", "limpar"};
        for (int i = 0; i < KEY_COUNT; i++) {
            float kx = left + (i % KEY_COLS) * (keyW + gap), ky = top + (i / KEY_COLS) * (keyH + gap);
            boolean on = !inResults && i == keyFocus;
            cell.set(kx, ky, kx + keyW, ky + keyH);
            fill.setColor(on ? 0xFF0A84FF : mix(0xFFE0E0E6, 0xFF48484A, night));
            c.drawRoundRect(cell, 12 * k, 12 * k, fill);
            String label = i < 26 ? String.valueOf(keyChar(i)) : extra[i - 26];
            strong.setColor(on ? 0xFFFFFFFF : ink);
            Paint p = i < 26 ? strong : meta;
            p.setColor(on ? 0xFFFFFFFF : ink);
            c.drawText(label, cell.centerX() - p.measureText(label) / 2, cell.centerY() + Ui.halfCap(p), p);
        }
        // The games
        float rx = left + boxW + 44 * k, rw = panel.right - 40 * k - rx, rowH = 84 * k;
        boolean showClubs = clubs.size() > 1;
        float clubsH = showClubs ? 64 * k : 0;
        int visible = Math.max(1, (int) ((panel.height() - 140 * k - clubsH) / rowH));
        // The rows: in Flamengo's history the games sit under a heading for each year, which opens and closes (String = a year)
        List<Object> lines = searchLines;
        resultFocus = Math.max(0, Math.min(resultFocus, lines.size() - 1));
        if (!lines.isEmpty()) {
            int focusRow = resultFocus;
            if (focusRow > 0 && (lines.get(focusRow - 1) instanceof String || lines.get(focusRow - 1) instanceof Heading)) focusRow--;      // show the heading above its first game
            if (focusRow < resultTop) resultTop = focusRow;
            if (resultFocus >= resultTop + visible) resultTop = resultFocus - visible + 1;
        }
        resultTop = Math.max(0, Math.min(resultTop, Math.max(0, lines.size() - visible)));
        meta.setColor(dim);
        int loading = histSearch ? yearsLoading() : 0;
        String more = loading > 0 ? "  ·  carregando " + loading + (loading == 1 ? " ano…" : " anos…") : "";
        String count = query.isEmpty() ? (histSearch ? "Clube, campeonato ou ano (desde " + Football.FIRST_SEASON + ")" + more : "Os jogos do clube aparecem aqui")
                : found.isEmpty() ? (loading > 0 ? "Procurando" + more : "Nenhum jogo encontrado") : found.size() + (found.size() == 1 ? " jogo" : " jogos") + more;
        c.drawText(count, rx, panel.top + 62 * k, meta);
        float listTop = panel.top + 84 * k + clubsH;
        if (showClubs) drawClubs(c, k, night, rx, panel.top + 84 * k, rw, ink, dim);
        for (int row = resultTop; row < Math.min(lines.size(), resultTop + visible); row++) {
            float y = listTop + (row - resultTop) * rowH;
            if (lines.get(row) instanceof String) {      // a year's heading: a card that opens or closes it
                String year = (String) lines.get(row);
                int n = yearCount(year);
                boolean onYear = inResults && row == resultFocus;
                boolean open = false;
                if (row + 1 < lines.size() && lines.get(row + 1) instanceof Football.Game) open = true;
                cell.set(rx, y + 6 * k, rx + rw, y + rowH - 6 * k);
                fill.setColor(onYear ? 0xFF0A84FF : mix(0x66FFFFFF, 0x2AFFFFFF, night));
                c.drawRoundRect(cell, 14 * k, 14 * k, fill);
                float mid = cell.centerY();
                drawChevron(c, k, rx + 34 * k, mid, open, onYear ? 0xFFFFFFFF : ink);
                strong.setColor(onYear ? 0xFFFFFFFF : ink);
                c.drawText(year, rx + 66 * k, mid + Ui.halfCap(strong), strong);
                meta.setColor(onYear ? 0xDDFFFFFF : dim);
                c.drawText(n + (n == 1 ? " jogo" : " jogos"), rx + 66 * k + strong.measureText(year) + 16 * k, mid + Ui.halfCap(meta), meta);
                continue;
            }
            if (lines.get(row) instanceof Heading) {      // the day and the competition of the games under it
                String text = ((Heading) lines.get(row)).text;
                header.setColor(ink);
                c.drawText(ellipsize(text, header, rw - 24 * k), rx + 12 * k, y + rowH - 22 * k, header);
                fill.setColor(mix(0x26000000, 0x33FFFFFF, night));
                c.drawRect(rx + 12 * k, y + rowH - 10 * k, rx + rw - 12 * k, y + rowH - 8 * k, fill);
                continue;
            }
            Football.Game g = (Football.Game) lines.get(row);
            boolean on = inResults && row == resultFocus;
            cell.set(rx, y + 2 * k, rx + rw, y + rowH - 4 * k);
            fill.setColor(on ? 0xFF0A84FF : mix(0xFFFFFFFF, 0xFF3A3A3C, night));
            c.drawRoundRect(cell, 14 * k, 14 * k, fill);
            boolean live = g.status == Football.LIVE;
            String when = live ? "Ao vivo" : (histSearch ? fullDate(g.date) : clock(g)) + (histSearch ? " · " + clock(g) : "");
            meta.setColor(on ? 0xDDFFFFFF : live ? ink : dim);
            String detail = histSearch ? when + " · " + g.competition : when + (g.round.isEmpty() ? "" : " · " + g.round);
            c.drawText(ellipsize(detail, meta, rw - 32 * k), rx + 20 * k, y + 32 * k, meta);
            String score = g.homeGoals >= 0 && g.awayGoals >= 0 && g.status != Football.UPCOMING ? g.homeGoals + " x " + g.awayGoals : "x";
            name.setColor(on ? 0xFFFFFFFF : ink);
            name.setTextSize(28 * k);
            String line = g.home + "  " + score + "  " + g.away;
            c.drawText(ellipsize(line, name, rw - 32 * k), rx + 20 * k, y + 66 * k, name);
        }
        meta.setColor(dim);
        String hint = inResults && onClubs ? "← → clube · OK marca ou tira a ★ (Meus times) · ↓ jogos · Voltar fecha" : inResults ? (histSearch ? "↑ ↓ anos e jogos · OK abre o ano ou os gols · ← teclado · Voltar fecha" : "↑ ↓ jogos · OK abre · ← teclado · Voltar fecha")
                : "↑ ↓ ← → letras · OK digita · → jogos · Voltar fecha";
        c.drawText(hint, panel.left + 40 * k, panel.bottom - 22 * k, meta);
    }

    /** "Onde assistir": the ways to watch the game, one per line. */
    private void drawChooser(Canvas c, float k, float night, RectF area, int ink, int dim) {
        float w = 940 * k, rowH = 80 * k;
        float fixed = 138 * k + (blockedNote.isEmpty() ? 0 : 50 * k) + 72 * k;
        // As many ways as fit between the tabs and the shelf; the rest scroll with the focus.
        int visible = Math.max(2, Math.min(options.size(), (int) ((area.height() + 40 * k - fixed) / rowH)));
        if (choiceFocus < choiceTop) choiceTop = choiceFocus;
        if (choiceFocus >= choiceTop + visible) choiceTop = choiceFocus - visible + 1;
        choiceTop = Math.max(0, Math.min(choiceTop, options.size() - visible));
        float h = fixed + rowH * visible;
        RectF panel = pickPanel, line = pickLine;
        panel.set(area.centerX() - w / 2, area.top - 6 * k, area.centerX() + w / 2, area.top - 6 * k + h);
        // A darker veil over the list, a lighter panel with an edge and a shadow, the heading set apart by a rule.
        fill.setColor(0xB3000000);
        c.drawRect(area.left - EDGE * k, area.top - EDGE * k, area.right + EDGE * k, area.bottom + EDGE * k, fill);
        panel.offset(0, 10 * k);
        fill.setColor(0x66000000);
        c.drawRoundRect(panel, 26 * k, 26 * k, fill);
        panel.offset(0, -10 * k);
        fill.setColor(mix(0xFFFFE4E1, 0xFF8C1D24, night));
        c.drawRoundRect(panel, 26 * k, 26 * k, fill);
        fill.setStyle(Paint.Style.STROKE);
        fill.setStrokeWidth(3 * k);
        fill.setColor(mix(0x40000000, 0xB3FFFFFF, night));
        c.drawRoundRect(panel, 26 * k, 26 * k, fill);
        fill.setStyle(Paint.Style.FILL);
        // The game is the heading; "Onde assistir" is the small label above it.
        int soft = mix(0xFF7A4A4A, 0xFFFFD9D6, night);   // the small texts: a pale pink on the red panel
        meta.setColor(soft);
        c.drawText("ONDE ASSISTIR", panel.left + 40 * k, panel.top + 46 * k, meta);
        title.setColor(night > 0.5f ? 0xFFFFFFFF : INK);
        if (choiceGame != null) {
            String game = ellipsize(choiceGame.home + " x " + choiceGame.away, title, w - 80 * k);
            c.drawText(game, panel.left + 40 * k, panel.top + 100 * k, title);
        }
        fill.setColor(mix(0x1F000000, 0x2EFFFFFF, night));
        c.drawRect(panel.left + 24 * k, panel.top + 124 * k, panel.right - 24 * k, panel.top + 126 * k, fill);
        float top = panel.top + 138 * k;
        for (int i = choiceTop; i < choiceTop + visible; i++) {
            Football.Channel option = options.get(i);
            float y = top + (i - choiceTop) * rowH;
            boolean chosen = i == choiceFocus;
            if (chosen) {
                line.set(panel.left + 16 * k, y + 4 * k, panel.right - 16 * k, y + rowH - 4 * k);
                fill.setColor(0xFF0A84FF);
                c.drawRoundRect(line, 16 * k, 16 * k, fill);
            }
            int paren = option.name.indexOf('(');
            String label = (paren > 0 && option.kind == Football.Channel.OPEN_TV ? option.name.substring(0, paren) : option.name).trim();
            String places = paren > 0 && option.name.endsWith(")") ? option.name.substring(paren + 1, option.name.length() - 1) : "";
            String how = option.kind == Football.Channel.OPEN_TV ? "TV aberta, pela antena" + (places.isEmpty() ? "" : " · " + places)
                    : option.kind == Football.Channel.CLARO ? (option.app ? "Claro tv+ (app)" : "Claro tv+")
                    : option.kind == Football.Channel.YOUTUBE ? "No app do YouTube" : "No aplicativo";
            // the app's icon in front of the channel: Live TV for the antenna, Claro tv+ for the pay channels
            float tx = panel.left + 44 * k, size = 52 * k;
            String pkg = i < optionIcons.size() ? optionIcons.get(i) : null;
            if (pkg != null) {
                if (!appIcons.containsKey(pkg)) loadIcon(pkg);
                Bitmap b = appIcons.get(pkg);
                if (b != null) {
                    float iw = size * b.getWidth() / b.getHeight(), iy = y + (rowH - size) / 2;
                    float ix = tx + (2 * size - iw) / 2;      // an app's square icon centred in a logo's width
                    iconBox.set(ix, iy, ix + iw, iy + size);
                    c.drawBitmap(b, null, iconBox, image);
                }
            }
            if (anyIcon) tx += 2 * size + 22 * k;      // the names in one column, with or without an icon
            strong.setColor(chosen ? 0xFFFFFFFF : ink);
            c.drawText(ellipsize(label, strong, panel.right - 56 * k - tx), tx, y + 36 * k, strong);
            meta.setColor(chosen ? 0xDDFFFFFF : soft);
            c.drawText(ellipsize(how, meta, panel.right - 40 * k - tx), tx, y + 64 * k, meta);
        }
        if (options.size() > visible) {
            // "2 de 5", and an arrow on the side where more are hidden.
            meta.setColor(soft);
            String count = (choiceFocus + 1) + " de " + options.size() + (choiceTop > 0 ? "  ↑" : "") + (choiceTop + visible < options.size() ? "  ↓" : "");
            c.drawText(count, panel.right - 40 * k - meta.measureText(count), panel.top + 46 * k, meta);
        }
        float bottom = top + visible * rowH;
        if (!blockedNote.isEmpty()) {
            meta.setColor(soft);
            c.drawText(ellipsize(blockedNote, meta, w - 80 * k), panel.left + 40 * k, bottom + 34 * k, meta);
            bottom += 50 * k;
        }
        meta.setColor(soft);
        String hint = "↑ ↓ escolher · OK abre · Voltar fecha";
        c.drawText(hint, panel.centerX() - meta.measureText(hint) / 2, panel.bottom - 24 * k, meta);
    }

    private void card(Canvas c, float k, float x, float y, float h, boolean focused, float night) {
        card(c, k, x, y, WIDTH, h, focused, night);
    }

    /** A day's (or group's) "Abrir tudo" or "Fechar tudo", right of its title: blue while it has the focus. */
    private void drawBulk(Canvas c, float k, Row r, float x, float y, float night) {
        float bl = x + (WIDTH - COMP_BTN_W) * k;
        box.set(bl, y, x + WIDTH * k, y + r.height * k);
        fill.setColor(onCompBtn ? 0xFF0A84FF : mix(0xF2FFFFFF, 0x26FFFFFF, night));
        c.drawRoundRect(box, 16 * k, 16 * k, fill);
        String what = r.bulk == 1 ? "Abrir tudo" : "Fechar tudo";
        strong.setColor(onCompBtn ? 0xFFFFFFFF : mix(INK, WHITE, night));
        c.drawText(what, box.centerX() - strong.measureText(what) / 2, box.centerY() + Ui.halfCap(strong), strong);
    }

    /** A card `w` wide (1920×1080 units); the lists' own are WIDTH wide. */
    private void card(Canvas c, float k, float x, float y, float w, float h, boolean focused, float night) {
        box.set(x, y, x + w * k, y + h * k);
        float r = 18 * k;
        if (focused) {
            fill.setColor(0x24000000);
            box.offset(0, 6 * k);
            c.drawRoundRect(box, r, r, fill);
            box.offset(0, -6 * k);
            fill.setColor(0xFFFFFFFF);
        } else {
            fill.setColor(mix(0x99FFFFFF, 0x1AFFFFFF, night));
        }
        c.drawRoundRect(box, r, r, fill);
    }

    private void drawRow(Canvas c, float k, Row r, boolean focused, float x, float y, int ink, int dim, float night) {
        if (r.type == COMP) {
            // Focused, the title is a blue card (a white one while its table's button, on the right, has the focus)
            boolean btn = focused && r.linked;
            boolean blue = focused && !(btn && onCompBtn);
            float right = x + (btn ? WIDTH - COMP_BTN_W - SEARCH_GAP : WIDTH) * k;
            if (focused) {
                box.set(x, y + 4 * k, right, y + (r.height - 4) * k);
                fill.setColor(blue ? 0xFF0A84FF : mix(0xF2FFFFFF, 0x26FFFFFF, night));
                c.drawRoundRect(box, 18 * k, 18 * k, fill);
            }
            int soft = blue ? 0xDDFFFFFF : dim;
            comp.setColor(blue ? 0xFFFFFFFF : focused ? mix(INK, WHITE, night) : dim);
            // The country's flag (the competition's own symbol, for an international one), the name, its games, the arrow
            boolean dark = night > 0.5f;
            float cy = y + r.height * k / 2 + 2 * k;
            float tx = x + 20 * k + Math.max(badge(c, k, r.text, x + 20 * k, cy, BADGE * k, dark), BADGE * k) + 20 * k;
            String hint = blue ? (r.open ? "OK recolhe" : "OK mostra os jogos") : "";
            meta.setColor(soft);
            String count = r.count == 1 ? "1 jogo" : r.count + " jogos";
            float tail = 16 * k + meta.measureText(count) + 40 * k;
            float room = right - tx - 28 * k - tail - (hint.isEmpty() ? 0 : meta.measureText(hint) + 24 * k);
            String label = ellipsize(r.text, comp, room);
            c.drawText(label, tx, cy + Ui.halfCap(comp) + 4 * k, comp);
            float after = tx + comp.measureText(label) + 16 * k;
            c.drawText(count, after, cy + Ui.halfCap(meta) + 4 * k, meta);
            drawChevron(c, k, after + meta.measureText(count) + 24 * k, cy + 3 * k, r.open, soft);
            if (!hint.isEmpty()) c.drawText(hint, right - 28 * k - meta.measureText(hint), cy + Ui.halfCap(meta) + 4 * k, meta);
            if (btn) {      // its table's button: "Tabela", or "Chaveamento" for a cup with only a bracket
                float bl = x + (WIDTH - COMP_BTN_W) * k;
                box.set(bl, y + 4 * k, x + WIDTH * k, y + (r.height - 4) * k);
                fill.setColor(onCompBtn ? 0xFF0A84FF : mix(0xF2FFFFFF, 0x26FFFFFF, night));
                c.drawRoundRect(box, 18 * k, 18 * k, fill);
                String what = !Football.hasTable(r.text) && Football.hasBracket(r.text) ? "Chaveamento" : "Tabela";
                int on = onCompBtn ? 0xFFFFFFFF : mix(INK, WHITE, night);
                strong.setColor(on);
                float iw = 30 * k, w = iw + 14 * k + strong.measureText(what), lx = box.centerX() - w / 2;
                drawBracket(c, k, lx, cy, on);
                c.drawText(what, lx + iw + 14 * k, cy + Ui.halfCap(strong) + 2 * k, strong);
            }
            return;
        }
        if (r.type == NOTE) {
            meta.setColor(dim);
            c.drawText(ellipsize(r.text, meta, (WIDTH - 40) * k), x + 20 * k, y + r.height * k / 2 + Ui.halfCap(meta), meta);
            return;
        }
        boolean search = r.type == FILTER && onSearch;       // the focus is on the round search button, not on the row
        boolean mode = r.type == FILTER && onMode;           // or on the mode button
        boolean favB = r.type == FILTER && onFavs, tabB = r.type == FILTER && onTables;
        boolean bulkBtn = focused && r.bulk > 0;             // the day's "Abrir tudo" button shows on its right
        boolean row = focused && !search && !mode && !favB && !tabB && !(bulkBtn && onCompBtn);
        float inset = r.type == DAY ? 36 * k : 0;            // a day sits a little in from the group it belongs to
        float rowW = bulkBtn ? WIDTH - COMP_BTN_W - SEARCH_GAP : WIDTH;
        if (bulkBtn) drawBulk(c, k, r, x, y, night);
        if (inset > 0) {
            box.set(x + inset, y, x + rowW * k, y + r.height * k);
            if (row) {
                fill.setColor(0x24000000);
                box.offset(0, 6 * k);
                c.drawRoundRect(box, 16 * k, 16 * k, fill);
                box.offset(0, -6 * k);
                fill.setColor(0xFFFFFFFF);
            } else {
                fill.setColor(mix(0x66FFFFFF, 0x12FFFFFF, night));
            }
            c.drawRoundRect(box, 16 * k, 16 * k, fill);
        } else if (r.type == FILTER) {
            // Two separate cards on the line: the competitions, and (a gap apart) the round search button
            card(c, k, x, y, WIDTH - SEARCH_W - SEARCH_GAP - MODE_W - SEARCH_GAP - TABLES_W - SEARCH_GAP - FAV_W - SEARCH_GAP, r.height, row, night);
        } else {
            card(c, k, x, y, rowW, r.height, row, night);
        }
        if (row) {
            ink = INK;
            dim = DIM;
        }
        float mid = y + r.height * k / 2;
        if (r.type == FILTER) {
            header.setColor(ink);
            c.drawText("Campeonatos", x + 28 * k, mid + Ui.halfCap(header), header);
            meta.setColor(dim);
            c.drawText(r.text, x + 28 * k + header.measureText("Campeonatos") + 20 * k, mid + Ui.halfCap(meta), meta);
            float edge = x + (WIDTH - SEARCH_W - SEARCH_GAP - MODE_W - SEARCH_GAP - TABLES_W - SEARCH_GAP - FAV_W - SEARCH_GAP - 28) * k;
            if (focused) {
                meta.setColor(mix(0xFF6E6E73, 0xFF98989D, night));
                String ok = "OK para escolher";
                float used = x + 28 * k + header.measureText("Campeonatos") + 20 * k + meta.measureText(r.text) + 24 * k;
                if (row && edge - meta.measureText(ok) > used) c.drawText(ok, edge - meta.measureText(ok), mid + Ui.halfCap(meta), meta);
            }
            // The mode button: how the list is arranged (OK switches it), its own card between the row and the search button
            float ml = x + (WIDTH - SEARCH_W - SEARCH_GAP - MODE_W) * k;
            card(c, k, ml, y, MODE_W, r.height, mode, night);
            String label = byTime ? "Por horário" : "Por liga";
            strong.setColor(mode ? INK : mix(INK, WHITE, night));
            c.drawText(label, ml + (MODE_W * k - strong.measureText(label)) / 2, mid + Ui.halfCap(strong), strong);
            // The "Meus times" button: only the games of the clubs with a star (blue while it is on)
            float tl = ml - (TABLES_W + SEARCH_GAP) * k;
            card(c, k, tl, y, TABLES_W, r.height, tabB, night);
            String tabLabel = "Tabelas";
            strong.setColor(tabB ? INK : mix(INK, WHITE, night));
            c.drawText(tabLabel, tl + (TABLES_W * k - strong.measureText(tabLabel)) / 2, mid + Ui.halfCap(strong), strong);
            float fl = tl - (FAV_W + SEARCH_GAP) * k;
            card(c, k, fl, y, FAV_W, r.height, favB, night);
            String favLabel = "★ Meus times";
            strong.setColor(favsOn ? 0xFF0A84FF : favB ? INK : mix(INK, WHITE, night));
            c.drawText(favLabel, fl + (FAV_W * k - strong.measureText(favLabel)) / 2, mid + Ui.halfCap(strong), strong);
            // The search button: its own card (white when it has the focus), with the magnifying glass
            float bl = x + (WIDTH - SEARCH_W) * k;
            card(c, k, bl - x + x, y, SEARCH_W, r.height, search, night);
            drawLens(c, k, bl + (SEARCH_W * k) / 2 - 15 * k, mid + 3 * k, search ? INK : mix(INK, WHITE, night));
            return;
        }
        if (r.type == HEADER) {
            drawChevron(c, k, x + 40 * k, mid, r.open, ink);
            header.setColor(ink);
            c.drawText(r.text, x + 72 * k, mid + Ui.halfCap(header), header);
            meta.setColor(mix(dim, ink, 0.5f));
            c.drawText("(" + r.count + ")", x + 72 * k + header.measureText(r.text) + 18 * k, mid + Ui.halfCap(meta), meta);
            return;
        }
        if (r.type == DAY) {
            drawChevron(c, k, x + inset + 34 * k, mid, r.open, ink);
            strong.setColor(ink);
            c.drawText(r.text, x + inset + 66 * k, mid + Ui.halfCap(strong), strong);
            meta.setColor(mix(dim, ink, 0.5f));
            c.drawText("(" + r.count + ")", x + inset + 66 * k + strong.measureText(r.text) + 16 * k, mid + Ui.halfCap(meta), meta);
            return;
        }
        drawGame(c, k, r.game, focused, x, y, ink, dim);
    }

    /** A magnifying glass: a ring and a handle, `left` its left edge and `cy` the line's middle. */
    private void drawLens(Canvas c, float k, float left, float cy, int color) {
        float r = 10 * k, cx = left + r + 2 * k, cyRing = cy - 3 * k;
        fill.setStyle(Paint.Style.STROKE);
        fill.setStrokeWidth(3.4f * k);
        fill.setStrokeCap(Paint.Cap.ROUND);
        fill.setColor(color);
        c.drawCircle(cx, cyRing, r, fill);
        c.drawLine(cx + r * 0.72f, cyRing + r * 0.72f, cx + r * 0.72f + 9 * k, cyRing + r * 0.72f + 9 * k, fill);
        fill.setStrokeCap(Paint.Cap.BUTT);
        fill.setStyle(Paint.Style.FILL);
    }

    /** A small bracket (two pairs meeting in one), 30 wide, `left` its left edge and `cy` the line's middle. */
    private void drawBracket(Canvas c, float k, float left, float cy, int color) {
        fill.setStyle(Paint.Style.STROKE);
        fill.setStrokeWidth(2.6f * k);
        fill.setStrokeCap(Paint.Cap.ROUND);
        fill.setColor(color);
        float t = cy - 11 * k;
        c.drawLine(left + 2 * k, t + 2 * k, left + 9 * k, t + 2 * k, fill);
        c.drawLine(left + 9 * k, t + 2 * k, left + 9 * k, t + 9 * k, fill);
        c.drawLine(left + 2 * k, t + 9 * k, left + 9 * k, t + 9 * k, fill);
        c.drawLine(left + 2 * k, t + 13 * k, left + 9 * k, t + 13 * k, fill);
        c.drawLine(left + 9 * k, t + 13 * k, left + 9 * k, t + 20 * k, fill);
        c.drawLine(left + 2 * k, t + 20 * k, left + 9 * k, t + 20 * k, fill);
        c.drawLine(left + 9 * k, t + 5.5f * k, left + 15 * k, t + 5.5f * k, fill);
        c.drawLine(left + 9 * k, t + 16.5f * k, left + 15 * k, t + 16.5f * k, fill);
        c.drawLine(left + 15 * k, t + 5.5f * k, left + 15 * k, t + 16.5f * k, fill);
        c.drawLine(left + 15 * k, t + 11 * k, left + 21 * k, t + 11 * k, fill);
        c.drawRect(left + 21 * k, t + 7 * k, left + 28 * k, t + 15 * k, fill);
        fill.setStrokeCap(Paint.Cap.BUTT);
        fill.setStyle(Paint.Style.FILL);
    }

    private void drawChevron(Canvas c, float k, float cx, float cy, boolean open, int color) {
        float s = 9 * k;
        triangle.reset();
        if (open) {
            triangle.moveTo(cx - s, cy - s * 0.5f);
            triangle.lineTo(cx + s, cy - s * 0.5f);
            triangle.lineTo(cx, cy + s * 0.7f);
        } else {
            triangle.moveTo(cx - s * 0.5f, cy - s);
            triangle.lineTo(cx - s * 0.5f, cy + s);
            triangle.lineTo(cx + s * 0.7f, cy);
        }
        triangle.close();
        fill.setColor(color);
        c.drawPath(triangle, fill);
    }

    private static final SimpleDateFormat KEY_FORMAT = new SimpleDateFormat("yyyy-MM-dd", Locale.US);
    static {
        KEY_FORMAT.setTimeZone(TimeZone.getTimeZone("America/Sao_Paulo"));
    }

    /** "Hoje", "Amanhã", "Ontem" or "qui., 29 out.". */
    private static String dayLabel(String date) {
        String today = Football.today();
        if (date.equals(today)) return "Hoje";
        try {
            long at = KEY_FORMAT.parse(date).getTime();
            long days = Math.round((at - KEY_FORMAT.parse(today).getTime()) / 86_400_000.0);
            if (days == 1) return "Amanhã";
            if (days == -1) return "Ontem";
            return shortDate(date);
        } catch (ParseException e) {
            return date;
        }
    }

    /** "qui., 29 out." */
    private static String shortDate(String date) {
        try {
            java.util.Calendar cal = java.util.Calendar.getInstance(TimeZone.getTimeZone("America/Sao_Paulo"));
            cal.setTimeInMillis(KEY_FORMAT.parse(date).getTime() + 12 * 3_600_000L);
            return WEEKDAYS[cal.get(java.util.Calendar.DAY_OF_WEEK) - 1] + "., " + cal.get(java.util.Calendar.DAY_OF_MONTH) + " "
                    + MONTHS[cal.get(java.util.Calendar.MONTH)] + ".";
        } catch (ParseException e) {
            return date;
        }
    }

    private static String clock(Football.Game g) {
        return g.time.replace('h', ':');
    }

    /**
     * The competition's symbol, or else its country's flat flag, in a box `size` high at (left, centerY); returns the width it
     * took (0 when there is nothing to show), to place the name after it. Nothing is drawn until the picture is loaded.
     */
    /** A picture (a league's symbol) fitted in a square of `size` whose left edge is `left`; nothing until it is loaded. */
    /** A globe drawn with lines (outline, equator, two parallels and a meridian): the symbol of a competition between countries. */
    /** Rough outlines (x, y from 0 to 1) of the continents of the continental cups. */
    private static final float[][] MAPS = {
        // Africa
        {0.20f, 0.12f, 0.32f, 0.06f, 0.50f, 0.05f, 0.62f, 0.03f, 0.66f, 0.10f, 0.72f, 0.14f, 0.80f, 0.12f, 0.88f, 0.15f, 0.92f, 0.22f,
         0.90f, 0.34f, 0.96f, 0.46f, 1.00f, 0.50f, 0.94f, 0.58f, 0.86f, 0.66f, 0.84f, 0.74f, 0.80f, 0.86f, 0.70f, 0.94f, 0.62f, 1.00f,
         0.52f, 1.00f, 0.46f, 0.90f, 0.44f, 0.74f, 0.42f, 0.62f, 0.44f, 0.56f, 0.34f, 0.56f, 0.24f, 0.56f, 0.16f, 0.52f, 0.08f, 0.54f,
         0.04f, 0.46f, 0.02f, 0.38f, 0.08f, 0.28f, 0.14f, 0.18f},
        // Europe
        {0.04f, 0.62f, 0.04f, 0.78f, 0.14f, 0.88f, 0.28f, 0.84f, 0.34f, 0.74f, 0.40f, 0.74f, 0.44f, 0.78f, 0.52f, 0.94f, 0.56f, 0.90f,
         0.54f, 0.80f, 0.60f, 0.72f, 0.64f, 0.78f, 0.70f, 0.90f, 0.76f, 0.84f, 0.80f, 0.74f, 0.90f, 0.74f, 1.00f, 0.70f, 1.00f, 0.30f,
         0.90f, 0.12f, 0.76f, 0.06f, 0.68f, 0.14f, 0.62f, 0.04f, 0.52f, 0.12f, 0.46f, 0.28f, 0.50f, 0.38f, 0.44f, 0.40f, 0.36f, 0.42f,
         0.30f, 0.40f, 0.22f, 0.46f, 0.14f, 0.52f, 0.10f, 0.58f},
        // North America
        {0.04f, 0.04f, 0.30f, 0.02f, 0.46f, 0.08f, 0.52f, 0.22f, 0.44f, 0.36f, 0.50f, 0.46f, 0.40f, 0.50f, 0.30f, 0.40f, 0.14f, 0.28f},
        // South America
        {0.50f, 0.54f, 0.72f, 0.58f, 0.84f, 0.68f, 0.76f, 0.80f, 0.64f, 0.98f, 0.58f, 0.90f, 0.52f, 0.70f},
    };
    private final android.graphics.Path mapPath = new android.graphics.Path();

    /** The competition's map (Africa, Europe, the Americas) when it is a continent's cup; the globe otherwise. */
    private void drawGlobe(Canvas c, float cx, float cy, float size, float k, String competition) {
        int[] parts = competition.contains("Africana") ? new int[] {0} : competition.contains("Eurocopa") ? new int[] {1}
                : competition.contains("Copa América") ? new int[] {2, 3} : null;
        if (parts == null) {
            drawGlobe(c, cx, cy, size, k);
            return;
        }
        fill.setStyle(Paint.Style.FILL);
        fill.setColor(0xFF5C6270);
        float scale = size * (parts.length > 1 ? 1.0f : 1.0f);
        for (int part : parts) {
            float[] pts = MAPS[part];
            mapPath.reset();
            for (int i = 0; i < pts.length; i += 2) {
                float x = cx - scale / 2 + pts[i] * scale, y = cy - scale / 2 + pts[i + 1] * scale;
                if (i == 0) mapPath.moveTo(x, y); else mapPath.lineTo(x, y);
            }
            mapPath.close();
            c.drawPath(mapPath, fill);
        }
    }

    private void drawGlobe(Canvas c, float cx, float cy, float size, float k) {
        float r = size / 2;
        fill.setStyle(Paint.Style.STROKE);
        fill.setStrokeWidth(3 * k);
        fill.setColor(0xFF5C6270);
        c.drawCircle(cx, cy, r, fill);
        c.drawLine(cx - r, cy, cx + r, cy, fill);                                 // equator
        float dy = r * 0.5f, dx = (float) Math.sqrt(r * r - dy * dy);
        c.drawLine(cx - dx, cy - dy, cx + dx, cy - dy, fill);                     // the parallels
        c.drawLine(cx - dx, cy + dy, cx + dx, cy + dy, fill);
        dst.set(cx - r * 0.42f, cy - r, cx + r * 0.42f, cy + r);
        c.drawOval(dst, fill);                                                    // a meridian
        c.drawLine(cx, cy - r, cx, cy + r, fill);
        fill.setStyle(Paint.Style.FILL);
    }

    private void symbol(Canvas c, String url, float left, float centerY, float size) {
        Bitmap b = Crests.get(context, url, Crests.SMALL);
        if (b == null) return;
        float s = size / Math.max(b.getWidth(), b.getHeight());
        float bw = b.getWidth() * s, bh = b.getHeight() * s;
        dst.set(left + (size - bw) / 2, centerY - bh / 2, left + (size + bw) / 2, centerY + bh / 2);
        c.drawBitmap(b, null, dst, image);
    }

    private float badge(Canvas c, float k, String competition, float left, float centerY, float size, boolean dark) {
        String url = Football.logo(competition, dark);
        boolean flag = url.isEmpty();
        if (flag) url = Football.flagImage(competition);
        if (url.isEmpty()) {       // no logo and no country's flag (a continent's or the world's competition): a globe
            drawGlobe(c, left + size / 2, centerY, size * 0.86f, k, competition);
            return size;
        }
        Bitmap b = Crests.get(context, url, Crests.SMALL);
        float h = flag ? size * 0.7f : size;                 // a flag is a rectangle: a little lower than the symbol
        float w = flag ? h * (b != null ? (float) b.getWidth() / b.getHeight() : 1.5f) : size;
        if (b == null) return w;
        if (flag) {
            dst.set(left, centerY - h / 2, left + w, centerY + h / 2);
            clip.reset();
            clip.addRoundRect(dst, 4 * k, 4 * k, Path.Direction.CW);
            c.save();
            c.clipPath(clip);
            c.drawBitmap(b, null, dst, image);
            c.restore();
        } else {
            float s = size / Math.max(b.getWidth(), b.getHeight());
            float bw = b.getWidth() * s, bh = b.getHeight() * s;
            dst.set(left + (size - bw) / 2, centerY - bh / 2, left + (size + bw) / 2, centerY + bh / 2);
            c.drawBitmap(b, null, dst, image);
        }
        return w;
    }

    /** A crest in a square of `size` px centered at (cx, cy); nothing until it is loaded. */
    private void crest(Canvas c, float cx, float cy, float size, String url, int pixels) {
        Bitmap b = Crests.get(context, url, pixels);
        if (b == null) {
            if (!url.isEmpty()) crestsMissing = true;
            return;
        }
        float s = size / Math.max(b.getWidth(), b.getHeight());
        float w = b.getWidth() * s, h = b.getHeight() * s;
        dst.set(cx - w / 2, cy - h / 2, cx + w / 2, cy + h / 2);
        c.drawBitmap(b, null, dst, image);
    }

    /** A team's name at the usual size, or smaller (down to 78%) when it is too long, or cut with "…" past that. */
    /** Draws the name, right-aligned (ending at x) or from x; returns how wide it came out. */
    private float drawTeamName(Canvas c, float k, String text, float x, float baseline, float width, boolean rightAligned) {
        float usual = 30 * k;
        name.setTextSize(usual);
        float w = name.measureText(text);
        if (w > width) name.setTextSize(usual * Math.max(0.78f, width / w));
        String s = ellipsize(text, name, width);
        float out = name.measureText(s);
        c.drawText(s, rightAligned ? x - out : x, baseline, name);
        name.setTextSize(usual);
        return out;
    }

    private final Runnable rankRedraw = new Runnable() {
        @Override public void run() { host.redraw(); }
    };
    private Paint rankText, rankMove;

    /** How wide a club's place pill is ("7º ▲2"), 0 without one. */
    private float rankWidth(Football.Rank r, float k) {
        if (r == null) return 0;
        if (rankText == null || rankText.getTextSize() != 21 * k) {
            rankText = Ui.text(Ui.semibold, 21 * k, INK);
            rankMove = Ui.text(Ui.semibold, 17 * k, INK);
        }
        return rankText.measureText(r.text) + (r.move.isEmpty() ? 0 : 6 * k + rankMove.measureText(r.move)) + 24 * k;
    }

    /**
     * The club's place in the table, as a pill from x (or ending at x): tinted with its zone's color (the top places, the
     * relegation...), grey in mid-table; while the game is on, a green ▲ or red ▼ with the places gained or lost since kick-off.
     */
    private void drawRank(Canvas c, float k, Football.Rank r, float x, float mid, boolean endsAtX, int ink, boolean focused) {
        boolean darkMode = this.darkMode && !focused;      // the focused card is white in the dark look too
        float w = rankWidth(r, k), h = 34 * k, left = endsAtX ? x - w : x;
        int color = r.color == 0 ? (darkMode ? 0xFF9AA0A8 : 0xFF6B7078) : r.color;
        fill.setColor(Ui.alpha(color, darkMode ? 0.30f : 0.18f));
        dst.set(left, mid - h / 2, left + w, mid + h / 2);
        c.drawRoundRect(dst, h / 2, h / 2, fill);
        rankText.setColor(r.color == 0 ? (darkMode ? 0xFFD6DAE0 : 0xFF3C4048) : mix(color, darkMode ? 0xFFFFFFFF : ink, 0.35f));
        float tx = left + 12 * k, base = mid + Ui.halfCap(rankText);
        c.drawText(r.text, tx, base, rankText);
        if (!r.move.isEmpty()) {
            rankMove.setColor(r.change > 0 ? (darkMode ? 0xFF5BD27A : 0xFF248A3D) : (darkMode ? 0xFFFF6B6B : 0xFFD70015));
            c.drawText(r.move, tx + rankText.measureText(r.text) + 6 * k, base, rankMove);
        }
    }

    private void drawGame(Canvas c, float k, Football.Game g, boolean focused, float x, float y, int ink, int dim) {
        float line1 = y + 42 * k, line2 = y + 78 * k;
        boolean live = g.status == Football.LIVE;
        // Left: the time, or the minute while it runs; below it, the state.
        // Until the scoreboard answers, a game that began or ended is only the clock's guess: it says so, instead of looking like a live score
        // A running game's cached score older than 3 minutes is just as unreliable: it waits for the next answer
        boolean waiting = (!football.scoresReady() && !g.scored && (live || g.status == Football.FINISHED)) || (live && football.scoresOld());
        String top = live && !g.minute.isEmpty() ? g.minute : g.time;
        String below = live ? "AO VIVO" : g.status == Football.FINISHED ? "Encerrado" : g.status == Football.POSTPONED ? "Adiado" : "";
        strong.setColor(ink);
        // The minute can be a word ("Intervalo", "Prorrogação"): it shrinks to the room before the competition's symbol
        float room = 114 * k, size = strong.getTextSize(), natural = strong.measureText(top);
        if (natural > room) strong.setTextSize(Math.max(size * 0.62f, size * room / natural));
        c.drawText(ellipsize(top, strong, room), x + 28 * k, line1, strong);
        strong.setTextSize(size);
        // The competition's symbol on the right of the time (the international ones' too, which the competition's title keeps)
        String mark = Football.leagueLogo(g.competition, false);
        if (mark.isEmpty()) mark = Football.logo(g.competition, false);
        if (mark.isEmpty()) mark = Football.flagImage(g.competition);       // a competition with no symbol of its own: its country's flag
        boolean globe = mark.isEmpty() && !g.competition.isEmpty();          // and, with no country either, a globe
        // On a white patch, always, with the logo's version made for a light background: it looks the same whether the row
        // is focused (white) or not (dark). As tall as the usual row (GAME_H), less a thin margin; a fixed column.
        if (!mark.isEmpty() || globe) {
            float side = (GAME_H - 16) * k, left = x + 150 * k, patchTop = y + 8 * k;
            dst.set(left, patchTop, left + side, patchTop + side);
            fill.setColor(0xFFEDEDF1);      // a soft off-white: lighter than the dark rows, less glaring than pure white
            c.drawRoundRect(dst, 12 * k, 12 * k, fill);
            if (focused) {      // a thin edge, so the white patch stands out on the white focused row
                fill.setStyle(Paint.Style.STROKE);
                fill.setStrokeWidth(2 * k);
                fill.setColor(0x26000000);
                c.drawRoundRect(dst, 12 * k, 12 * k, fill);
                fill.setStyle(Paint.Style.FILL);
            }
            if (globe) drawGlobe(c, left + side / 2, patchTop + side / 2, side * 0.62f, k, g.competition);
            else symbol(c, mark, left + 6 * k, patchTop + side / 2, side - 12 * k);
        }
        if (!below.isEmpty()) {
            meta.setColor(live ? ink : dim);
            c.drawText(ellipsize(below, meta, 190 * k), x + 28 * k, line2, meta);
        }
        // Middle: home, its crest, the score, the away crest, away; below, the competition and round, then the scorers.
        float cx = x + 860 * k, gap = 84 * k, crest = (CREST - 8) * k;    // a little smaller and higher, to leave room for the label below
        crest(c, cx - gap - crest / 2, y + 34 * k, crest, g.homeLogo, Crests.SMALL);
        crest(c, cx + gap + crest / 2, y + 34 * k, crest, g.awayLogo, Crests.SMALL);
        name.setColor(ink);
        // each club's place in the table beside its name, on the outside
        football.ranks(g, rankRedraw);
        float hr = rankWidth(g.homeRank, k), ar = rankWidth(g.awayRank, k), pillMid = line1 - Ui.halfCap(name);
        float hx = cx - gap - crest - 12 * k, ax = cx + gap + crest + 12 * k;
        float hw = drawTeamName(c, k, g.home, hx, line1, 370 * k - (hr > 0 ? hr + 12 * k : 0), true);
        float aw = drawTeamName(c, k, g.away, ax, line1, 330 * k - (ar > 0 ? ar + 12 * k : 0), false);
        if (hr > 0) drawRank(c, k, g.homeRank, hx - hw - 12 * k, pillMid, true, ink, focused);
        if (ar > 0) drawRank(c, k, g.awayRank, ax + aw + 12 * k, pillMid, false, ink, focused);
        if (waiting) {      // where the score goes: a notice, in two short lines between the crests
            meta.setColor(dim);
            String a = "Aguardando", b = "placar";
            c.drawText(a, cx - meta.measureText(a) / 2, line1 - 14 * k, meta);
            c.drawText(b, cx - meta.measureText(b) / 2, line1 + 8 * k, meta);
        } else {
            drawScore(c, g.homeGoals >= 0 && g.awayGoals >= 0 ? String.valueOf(g.homeGoals) : "", g.homeGoals >= 0 && g.awayGoals >= 0 ? String.valueOf(g.awayGoals) : "",
                    cx, line1 + 2 * k, g.homeGoals >= 0 ? ink : dim, dim);
        }
        // the competition is the group's title, above (all together by time there is none: it goes on the line)
        String what = byTime ? (g.round.isEmpty() ? g.competition : g.competition + " · " + g.round) : g.round.isEmpty() ? g.competition : g.round;
        meta.setColor(focused || !darkMode ? 0xFF0A6FDB : 0xFF6CB4FF);    // blue, apart from the scorers' grey below
        String w = ellipsize(what, meta, 760 * k);
        c.drawText(w, cx - meta.measureText(w) / 2, line2 + 8 * k, meta);
        if (!waiting) drawGoals(c, k, g, cx, y + (GAME_H + 4) * k, dim);      // the scorers go with the score: stale together
        // Right: where to watch; once the game is over, the way to its goals.
        float right = x + (WIDTH - 28) * k;
        if (g.status == Football.FINISHED) {
            strong.setColor(ink);
            String goals = "▶ Ver os gols no YouTube";
            c.drawText(goals, right - strong.measureText(goals), line1, strong);
            meta.setColor(dim);
            String hint = focused ? "OK abre o vídeo" : g.youtubeUrl.isEmpty() ? "Busca no YouTube" : "Transmissão oficial";
            c.drawText(hint, right - meta.measureText(hint), line2, meta);
            return;
        }
        String where = g.broadcast.isEmpty() ? "Sem transmissão" : Football.shortBroadcast(g.broadcast);
        channel.setColor(g.broadcast.isEmpty() ? dim : ink);
        drawWhere(c, k, where, right, line1, 410 * k, channel, focused);
        meta.setColor(dim);
        String act = focused && !g.broadcast.isEmpty() ? "OK abre o app" : "Onde assistir";
        c.drawText(act, right - meta.measureText(act), line2, meta);
    }

    // MARK: - The channels' icons

    private final Map<String, Bitmap> appIcons = new HashMap<>();     // package → its icon (absent until asked, null while loading or without one)
    private final java.util.concurrent.ExecutorService iconLoader = java.util.concurrent.Executors.newSingleThreadExecutor();
    private final RectF iconBox = new RectF();

    /** A channel's own logo, bundled in assets/channels (from Wikimedia Commons): the TV channels have no app of their own. */
    private static String channelLogo(String name) {
        String n = name.toLowerCase(java.util.Locale.ROOT);
        if (n.contains("bandsports") || n.contains("band sports")) return "bandsports";
        if (n.contains("sportv")) return "sportv";
        if (n.contains("premiere")) return "premiere";
        if (n.contains("combate")) return "combate";
        if (n.contains("espn")) return "espn";
        if (n.contains("tnt")) return "tnt";
        if (n.contains("xsports") || n.contains("x sports")) return "xsports";
        if (n.contains("globoplay")) return null;      // the app, below
        if (n.equals("globo") || n.startsWith("globo ") || n.startsWith("globo(") || n.contains("tv globo")) return "globo";
        if (n.contains("record")) return "record";
        if (n.equals("sbt") || n.startsWith("sbt ") || n.startsWith("sbt(")) return "sbt";
        if (n.equals("band") || n.startsWith("band ") || n.startsWith("band(")) return "band";
        if (n.contains("redetv")) return "redetv";
        if (n.contains("tv brasil")) return "tvbrasil";
        if (n.contains("cultura")) return "cultura";
        if (n.contains("gazeta")) return "gazeta";
        return null;
    }

    /**
     * What stands for a way to watch: the channel's logo ("logo:globo"), else the app that shows it (YouTube, Globoplay,
     * Disney+...); null when there is neither.
     */
    private String iconApp(Football.Channel ch) {
        String logo = channelLogo(ch.name);
        if (logo != null) return "logo:" + logo;
        if (ch.kind == Football.Channel.OPEN_TV || ch.kind == Football.Channel.CLARO) return null;
        for (String p : ch.packages) if (host.installed(p)) return p;
        return null;
    }

    /** A channel's logo on a white badge twice as wide as tall, the logo fitted inside with a margin. */
    private Bitmap logoBadge(String name) {
        Bitmap logo;
        try (java.io.InputStream in = context.getAssets().open("channels/" + name + ".png")) {
            logo = android.graphics.BitmapFactory.decodeStream(in);
        } catch (java.io.IOException e) {
            return null;
        }
        if (logo == null) return null;
        int w = 208, h = 104;
        Bitmap out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        Canvas cv = new Canvas(out);
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
        p.setColor(0xFFFFFFFF);
        cv.drawRoundRect(new RectF(0, 0, w, h), 22, 22, p);
        float pad = 14, scale = Math.min((w - 2 * pad) / logo.getWidth(), (h - 2 * pad) / logo.getHeight());
        float lw = logo.getWidth() * scale, lh = logo.getHeight() * scale;
        cv.drawBitmap(logo, null, new RectF((w - lw) / 2, (h - lh) / 2, (w + lw) / 2, (h + lh) / 2), p);
        logo.recycle();
        return out;
    }

    private void loadIcon(final String pkg) {
        appIcons.put(pkg, null);
        iconLoader.execute(new Runnable() {
            @Override public void run() {
                Bitmap out = null;
                if (pkg.startsWith("logo:")) {
                    out = logoBadge(pkg.substring(5));
                } else try {
                    android.graphics.drawable.Drawable d = context.getPackageManager().getApplicationIcon(pkg);
                    int px = 96;
                    out = Bitmap.createBitmap(px, px, Bitmap.Config.ARGB_8888);
                    Canvas cv = new Canvas(out);
                    if (d instanceof android.graphics.drawable.AdaptiveIconDrawable) {
                        // an adaptive icon: its layers in a rounded square, the way the launcher shows it
                        android.graphics.drawable.AdaptiveIconDrawable a = (android.graphics.drawable.AdaptiveIconDrawable) d;
                        Bitmap full = Bitmap.createBitmap(px, px, Bitmap.Config.ARGB_8888);
                        Canvas fc = new Canvas(full);
                        int pad = Math.round(px * 0.25f);
                        if (a.getBackground() != null) {
                            a.getBackground().setBounds(-pad, -pad, px + pad, px + pad);
                            a.getBackground().draw(fc);
                        }
                        if (a.getForeground() != null) {
                            a.getForeground().setBounds(-pad, -pad, px + pad, px + pad);
                            a.getForeground().draw(fc);
                        }
                        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
                        p.setShader(new android.graphics.BitmapShader(full, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP));
                        cv.drawRoundRect(new RectF(0, 0, px, px), px * 0.22f, px * 0.22f, p);
                    } else {
                        d.setBounds(0, 0, px, px);
                        d.draw(cv);
                    }
                } catch (android.content.pm.PackageManager.NameNotFoundException | RuntimeException e) {
                    out = null;
                }
                final Bitmap icon = out;
                tableTick.post(new Runnable() {
                    @Override public void run() {
                        appIcons.put(pkg, icon);
                        host.redraw();
                    }
                });
            }
        });
    }

    /** "3 × 1" as ge draws it: the goals heavy, the × light and grey between them; without goals only the ×. Centered on cx. */
    private void drawScore(Canvas c, String home, String away, float cx, float base, int digits, int mark) {
        String times = "×";
        float gap = 18 * k();
        big.setColor(digits);
        cross.setColor(mark);
        float hw = big.measureText(home), aw = big.measureText(away), tw = cross.measureText(times);
        float x = cx - (hw + gap + tw + gap + aw) / 2;
        if (!home.isEmpty()) c.drawText(home, x, base, big);
        c.drawText(times, x + hw + gap, base, cross);
        if (!away.isEmpty()) c.drawText(away, x + hw + gap + tw + gap, base, big);
    }

    private float k() {
        return paintsFor;
    }

    /** The scorers under the score: the home side's to the left of the center, the away side's to the right. */
    private void drawGoals(Canvas c, float k, Football.Game g, float cx, float top, int dim) {
        if (g.goals.isEmpty()) return;
        goalText.setColor(dim);
        int home = 0, away = 0;
        for (Football.Goal goal : g.goals) {
            boolean h = goal.home;
            int line = h ? home++ : away++;
            if (line >= GOAL_MAX) continue;
            String text = goal.player + " " + goal.minute + (goal.kind.isEmpty() ? "" : " (" + goal.kind + ")");
            float base = top + (line + 1) * GOAL_LINE * k - 6 * k;
            if (h) {
                String s = ellipsize(text, goalText, 560 * k);
                c.drawText(s + " ⚽", cx - 22 * k - goalText.measureText(s + " ⚽"), base, goalText);
            } else {
                String s = ellipsize(text, goalText, 560 * k);
                c.drawText("⚽ " + s, cx + 22 * k, base, goalText);
            }
        }
    }

    // MARK: - Flamengo's card and calendar

    private Football.Game nextGame() {
        Football.Game best = null;
        for (Football.Game g : football.games()) {
            if (!g.flamengo() || !Football.proGame(g)) continue;
            if (g.status == Football.LIVE) return g;
            if (g.status == Football.FINISHED) continue;
            if (best == null || g.start < best.start) best = g;
        }
        // The schedule only looks a week ahead: ESPN's calendar gives the next game however far off it is
        for (Football.Game f : football.fixtures()) {
            if (f.start < System.currentTimeMillis()) continue;
            if (best != null && (f.start >= best.start || Math.abs(f.start - best.start) < 4 * 3_600_000L)) continue;
            best = f;
        }
        return best;
    }

    private String opponent(Football.Game g) {
        return g.home.contains(Football.TEAM) ? g.away : g.home;
    }

    // The Flamengo pictures in assets/flamengo: the card shows "torcida" and the calendar window shows "cristo", each
    // loaded once in the background (a full-size decode takes a moment on the TV).
    private static String[] photoNames;
    private static final Bitmap[] PHOTOS = new Bitmap[2];             // 0 = the card's, 1 = the window's
    private static final boolean[] PHOTO_LOADING = new boolean[2];
    private final android.graphics.Rect photoSrc = new android.graphics.Rect();
    private Bitmap blur, blurSource;    // a tiny copy of the card's picture, stretched to blur the background

    private String[] photoFiles() {
        if (photoNames == null) {
            try {
                photoNames = context.getAssets().list("flamengo");
            } catch (java.io.IOException e) {
                photoNames = new String[0];
            }
            if (photoNames == null) photoNames = new String[0];
            java.util.Arrays.sort(photoNames);
        }
        return photoNames;
    }

    /** The file for the card ("torcida") or the window ("cristo"); a missing one falls back to the other, or to any picture. */
    private String photoFile(boolean tall) {
        String[] files = photoFiles();
        String want = tall ? "cristo" : "torcida", other = tall ? "torcida" : "cristo", fallback = null;
        for (String f : files) {
            if (f.contains(want)) return f;
            if (f.contains(other) || fallback == null) fallback = f;
        }
        return fallback;
    }

    /** Which part of the picture shows (0 = top, 1 = bottom): the wide crop of the card, or the tall one of the window. */
    private static float focus(String file, boolean tall) {
        if (file.contains("torcida")) return tall ? 1f : 0.85f;
        if (file.contains("cristo")) return tall ? 0.85f : 1f;     // down to the Christ statue and the hills
        return tall ? 0.09f : 0.03f;
    }

    private Bitmap photo(boolean tall) {
        final int slot = tall ? 1 : 0;
        final String file = photoFile(tall);
        if (file == null) return null;
        synchronized (FootballPanel.class) {
            if (PHOTOS[slot] != null) return PHOTOS[slot];
            if (PHOTO_LOADING[slot]) return null;
            PHOTO_LOADING[slot] = true;
        }
        new Thread(() -> {
            Bitmap loaded = null;
            try (java.io.InputStream in = context.getAssets().open("flamengo/" + file)) {
                android.graphics.BitmapFactory.Options o = new android.graphics.BitmapFactory.Options();
                o.inPreferredConfig = Bitmap.Config.RGB_565;
                Bitmap raw = android.graphics.BitmapFactory.decodeStream(in, null, o);
                if (raw != null) {
                    float s = Math.min(1f, 900f / raw.getWidth());
                    loaded = s < 1 ? Bitmap.createScaledBitmap(raw, Math.round(raw.getWidth() * s), Math.round(raw.getHeight() * s), true) : raw;
                    if (loaded != raw) raw.recycle();
                }
            } catch (java.io.IOException | RuntimeException | OutOfMemoryError e) {
                AppLog.w("flamengo photo: " + e.getMessage());
            }
            synchronized (FootballPanel.class) {
                if (loaded != null) PHOTOS[slot] = loaded;
                PHOTO_LOADING[slot] = false;
            }
            if (loaded != null) new android.os.Handler(android.os.Looper.getMainLooper()).post(host::redraw);   // the screen is drawn on the main thread
        }, "flamengo-photo").start();
        return null;
    }

    /** The club's artwork: the card's picture (a wide crop) or the window's (a tall one), else its colors with the crest. */
    private void drawArt(Canvas c, float k, RectF art, float radius, boolean tall) {
        c.save();
        clip.reset();
        clip.addRoundRect(art, new float[] {radius, radius, 0, 0, 0, 0, radius, radius}, Path.Direction.CW);
        c.clipPath(clip);
        Bitmap p = photo(tall);
        if (p != null && !tall && p.getHeight() > p.getWidth() * 1.3f) {
            // A tall picture on the wide card: all of it, zoomed out, over a blurred copy of itself.
            if (blurSource != p) {      // a band of the picture with the card's proportions, shrunk: stretched back it is a soft glow
                int bandH = Math.max(1, Math.min(p.getHeight(), Math.round(p.getWidth() * art.height() / art.width())));
                int bandTop = Math.round((p.getHeight() - bandH) * 0.72f);
                Bitmap band = Bitmap.createBitmap(p, 0, bandTop, p.getWidth(), bandH);
                blur = Bitmap.createScaledBitmap(band, 40, Math.max(2, Math.round(40f * bandH / p.getWidth())), true);
                blurSource = p;
            }
            c.drawBitmap(blur, null, art, image);
            fill.setColor(0x73000000);
            c.drawRect(art, fill);
            float h = art.height() - 36 * k, w = p.getWidth() * h / p.getHeight();
            dst.set(art.centerX() - w / 2, art.top + 18 * k, art.centerX() + w / 2, art.top + 18 * k + h);
            c.save();
            clip.reset();
            clip.addRoundRect(dst, 16 * k, 16 * k, Path.Direction.CW);
            c.clipPath(clip);
            c.drawBitmap(p, null, dst, image);
            c.restore();
        } else if (p != null) {
            float scale = Math.max(art.width() / p.getWidth(), art.height() / p.getHeight());
            float vw = art.width() / scale, vh = art.height() / scale;
            float focus = focus(photoFile(tall), tall);
            int left = Math.round((p.getWidth() - vw) / 2), top = Math.round((p.getHeight() - vh) * focus);
            photoSrc.set(left, top, Math.round(left + vw), Math.round(top + vh));
            c.drawBitmap(p, photoSrc, art, image);
            // A soft shade at the bottom for the credit and the crest.
            if (!tall) {    // the window's picture is already dark at the bottom
                fill.setShader(new LinearGradient(0, art.bottom - 130 * k, 0, art.bottom, 0x00000000, 0xB3000000, Shader.TileMode.CLAMP));
                c.drawRect(art.left, art.bottom - 130 * k, art.right, art.bottom, fill);
                fill.setShader(null);
            }
        } else {
            artShader = new LinearGradient(art.left, art.top, art.right, art.bottom, 0xFFC8102E, 0xFF14090B, Shader.TileMode.CLAMP);
            fill.setShader(artShader);
            c.drawRect(art, fill);
            fill.setShader(null);
        }
        c.restore();
        if (p != null) {
            float s = 84 * k;
            crest(c, art.right - 22 * k - s / 2, art.bottom - 22 * k - s / 2, s, Football.FLAMENGO_LOGO, Crests.SMALL);
        } else {
            crest(c, art.centerX(), art.centerY(), Math.min(art.width(), art.height()) * 0.62f, Football.FLAMENGO_LOGO, Crests.LARGE);
        }
    }

    /**
     * The tab's games: the next one (live, or the first not played; null when none is set) first, then the ones after it
     * by date, then the results, latest first. The focus stays on the same game when the list is made again.
     */
    private void buildTeam() {
        Football.Game was = teamFocus >= 0 && teamFocus < teamSeq.size() ? teamSeq.get(teamFocus) : null;
        List<Football.Game> all = teamGames();
        Football.Game next = nextGame();
        teamSeq.clear();
        teamSeq.add(next);
        for (Football.Game g : all) {
            if (g.status == Football.FINISHED || g == next || (next != null && Math.abs(g.start - next.start) < 4 * 3_600_000L)) continue;
            if (g.start > System.currentTimeMillis() - 3 * 3_600_000L) teamSeq.add(g);
        }
        for (int i = all.size() - 1; i >= 0; i--) if (all.get(i).status == Football.FINISHED && all.get(i) != next) teamSeq.add(all.get(i));
        int keep = -1;
        for (int i = 0; was != null && i < teamSeq.size(); i++) {
            Football.Game g = teamSeq.get(i);
            if (g != null && g.start == was.start && g.home.equals(was.home)) keep = i;
        }
        teamFocus = keep >= 0 ? keep : Math.max(firstTeamFocus(), Math.min(teamFocus, teamSeq.size() - 1));
    }

    private int firstTeamFocus() {
        return !teamSeq.isEmpty() && teamSeq.get(0) == null && teamSeq.size() > 1 ? 1 : 0;
    }

    /** Flamengo's side of a played game: 'V', 'E' or 'D' (' ' without a score). */
    private static char result(Football.Game g) {
        if (g.homeGoals < 0 || g.awayGoals < 0) return ' ';
        boolean home = g.home.contains(Football.TEAM);
        int mine = home ? g.homeGoals : g.awayGoals, theirs = home ? g.awayGoals : g.homeGoals;
        return mine > theirs ? 'V' : mine == theirs ? 'E' : 'D';
    }

    private static final int WIN = 0xFF248A3D, LOSS = 0xFFD70015;

    /** A round mark with V, E or D: green, grey or red. */
    private void resultDot(Canvas c, float k, float cx, float cy, float size, char r, float night) {
        int col = r == 'V' ? mix(WIN, 0xFF30D158, night) : r == 'D' ? mix(LOSS, 0xFFFF453A, night) : mix(DIM, 0xFF98989D, night);
        fill.setColor(Ui.alpha(col, 0.16f));
        c.drawCircle(cx, cy, size / 2, fill);
        Paint t = Ui.text(Ui.semibold, size * 0.44f, col);
        String s = String.valueOf(r);
        c.drawText(s, cx - t.measureText(s) / 2, cy + Ui.halfCap(t), t);
    }

    /**
     * The Flamengo tab on one screen: the next game on top over the club's picture, the games after it and the results
     * under it (Up and Down, OK for where to watch or the goals, Left for the years before), and on the right the
     * campaign in the next game's championship and the last five results.
     */
    private void drawTeam(Canvas c, float k, float night, RectF area, int ink, int dim) {
        ink = mix(INK, WHITE, night);
        dim = mix(DIM, 0xFF98989D, night);
        if (teamSeq.isEmpty()) buildTeam();
        float side = 430 * k, gap = 16 * k, lw = area.width() - side - gap;
        float heroH = 200 * k;
        Football.Game next = teamSeq.isEmpty() ? null : teamSeq.get(0);
        drawHero(c, k, night, new RectF(area.left, area.top, area.left + lw, area.top + heroH), next, active && teamFocus == 0 && next != null);
        drawTeamList(c, k, night, new RectF(area.left, area.top + heroH + gap, area.left + lw, area.bottom), ink, dim);
        float rx = area.left + lw + gap;
        float campH = 236 * k;
        drawCampaign(c, k, night, new RectF(rx, area.top, area.right, area.top + campH), next, ink, dim);
        drawForm(c, k, night, new RectF(rx, area.top + campH + gap, area.right, area.bottom), ink, dim);
        if (hist) drawHistory(c, k, night, area, ink, dim);
        if (searching) drawSearch(c, k, night, area, ink, dim);
        if (choosing) drawChooser(c, k, night, area, ink, dim);
    }

    /** The next game over the club's picture: when, the clubs and where to watch it. */
    private void drawHero(Canvas c, float k, float night, RectF hero, Football.Game g, boolean focused) {
        float r = 24 * k;
        if (focused) {      // the blue ring of the focus, a little outside the card
            fill.setStyle(Paint.Style.STROKE);
            fill.setStrokeWidth(5 * k);
            fill.setColor(0xFF0A84FF);
            box.set(hero.left - 6 * k, hero.top - 6 * k, hero.right + 6 * k, hero.bottom + 6 * k);
            c.drawRoundRect(box, r + 6 * k, r + 6 * k, fill);
            fill.setStyle(Paint.Style.FILL);
        }
        c.save();
        clip.reset();
        clip.addRoundRect(hero, r, r, Path.Direction.CW);
        c.clipPath(clip);
        Bitmap p = photo(false);
        if (p != null) {
            float scale = Math.max(hero.width() / p.getWidth(), hero.height() / p.getHeight());
            float vw = hero.width() / scale, vh = hero.height() / scale;
            int left = Math.round((p.getWidth() - vw) / 2), top = Math.round((p.getHeight() - vh) * focus(photoFile(false), false));
            photoSrc.set(left, top, Math.round(left + vw), Math.round(top + vh));
            c.drawBitmap(p, photoSrc, hero, image);
            // dark on the left (the text) and a little everywhere, the picture's red still through it
            fill.setShader(new LinearGradient(hero.left, 0, hero.right, 0, new int[] {0xE0140306, 0xA0140306, 0x8C140306}, new float[] {0, 0.45f, 1}, Shader.TileMode.CLAMP));
            c.drawRect(hero, fill);
            fill.setShader(null);
        } else {
            fill.setShader(new LinearGradient(hero.left, hero.top, hero.right, hero.bottom, 0xFF2A0007, 0xFFC8102E, Shader.TileMode.CLAMP));
            c.drawRect(hero, fill);
            fill.setShader(null);
        }
        c.restore();
        float x = hero.left + 36 * k, cy = hero.centerY();
        Paint white = Ui.text(Ui.medium, 22 * k, 0xE6FFFFFF);
        if (g == null) {
            Paint t = Ui.text(Ui.semibold, 40 * k, 0xFFFFFFFF);
            c.drawText(football.games().isEmpty() ? "Carregando os jogos…" : "Nenhum jogo marcado", x, cy - 6 * k, t);
            c.drawText("O próximo aparece aqui assim que for marcado", x, cy + 34 * k, white);
            return;
        }
        boolean live = g.status == Football.LIVE;
        // the tag: "Próximo jogo" or "Ao vivo"
        String tag = live ? "AO VIVO" + (g.minute.isEmpty() ? "" : " · " + g.minute) : "PRÓXIMO JOGO";
        Paint tp = Ui.text(Ui.semibold, 19 * k, 0xFFFFFFFF);
        float tw = tp.measureText(tag) + 28 * k;
        fill.setColor(live ? 0xFFE0443A : 0x33FFFFFF);
        box.set(x, hero.top + 32 * k, x + tw, hero.top + 66 * k);
        c.drawRoundRect(box, 17 * k, 17 * k, fill);
        c.drawText(tag, x + 14 * k, box.centerY() + Ui.halfCap(tp), tp);
        Paint when = Ui.text(Ui.semibold, 50 * k, 0xFFFFFFFF);
        String day = live ? "Agora" : dayLabel(g.date);
        c.drawText(ellipsize(day, when, 300 * k), x, hero.top + 122 * k, when);
        // "dom 29/11 · 16:00 · Brasileirão - Série A": the short date, so the championship fits
        String dm = g.date.length() == 10 ? g.date.substring(8) + "/" + g.date.substring(5, 7) : g.date;
        String wd = shortDate(g.date);
        wd = wd.contains(".,") ? wd.substring(0, wd.indexOf(".,")) + " " : "";
        String sub = wd + dm + " · " + clock(g) + " · " + g.competition;
        c.drawText(ellipsize(sub, white, 540 * k), x, hero.top + 160 * k, white);      // under the crests, so it can run past them
        // the clubs, centered between the "when" and "where" blocks
        float mid = hero.left + hero.width() * 0.53f, cs = 84 * k;
        boolean flaHome = g.home.contains(Football.TEAM);
        String homeLogo = g.homeLogo.isEmpty() && flaHome ? Football.FLAMENGO_LOGO : g.homeLogo;
        String awayLogo = g.awayLogo.isEmpty() && !flaHome ? Football.FLAMENGO_LOGO : g.awayLogo;
        boolean scored = live && g.homeGoals >= 0 && g.awayGoals >= 0;
        String vs = scored ? g.homeGoals + " × " + g.awayGoals : "×";
        Paint sp = Ui.text(scored ? Ui.semibold : Ui.light, (scored ? 44 : 36) * k, 0xFFFFFFFF);
        float vw = sp.measureText(vs), half = vw / 2 + 24 * k;
        crest(c, mid - half - cs / 2, cy, cs, homeLogo, Crests.SMALL);
        crest(c, mid + half + cs / 2, cy, cs, awayLogo, Crests.SMALL);
        c.drawText(vs, mid - vw / 2, cy + Ui.halfCap(sp), sp);
        Paint clubs = Ui.text(Ui.semibold, 34 * k, 0xFFFFFFFF);
        String hn = g.home, an = g.away;
        float nameW = 240 * k;
        String hs = ellipsize(hn, clubs, nameW), as = ellipsize(an, clubs, nameW);
        c.drawText(hs, mid - half - cs - 18 * k - clubs.measureText(hs), cy + Ui.halfCap(clubs), clubs);
        c.drawText(as, mid + half + cs + 18 * k, cy + Ui.halfCap(clubs), clubs);
        // where to watch, at the right
        float right = hero.right - 34 * k;
        Paint lbl = Ui.text(Ui.medium, 20 * k, 0xCCFFFFFF);
        String w1 = g.broadcast.isEmpty() ? "Transmissão a confirmar" : "Onde assistir";
        c.drawText(w1, right - lbl.measureText(w1), hero.top + 62 * k, lbl);
        if (!g.broadcast.isEmpty()) {
            Paint chip = Ui.text(Ui.semibold, 21 * k, INK);
            String[] parts = Football.shortBroadcast(g.broadcast).split(",\\s*|\\s+e\\s+");
            float cx = right;
            for (int i = parts.length - 1; i >= 0 && i >= parts.length - 3; i--) {
                String t = parts[i].trim();
                if (t.isEmpty()) continue;
                float w = chip.measureText(t) + 32 * k;
                fill.setColor(0xFFFFFFFF);
                box.set(cx - w, hero.top + 82 * k, cx, hero.top + 122 * k);
                c.drawRoundRect(box, 20 * k, 20 * k, fill);
                c.drawText(t, cx - w + 16 * k, box.centerY() + Ui.halfCap(chip), chip);
                cx -= w + 10 * k;
            }
        }
        String hint = "OK abre onde assistir";
        Paint hp = Ui.text(Ui.medium, 19 * k, 0xB3FFFFFF);
        c.drawText(hint, right - hp.measureText(hint), hero.top + 160 * k, hp);
    }

    /** The games after the next one ("A seguir") and the results ("Resultados"), the focused one highlighted. */
    private void drawTeamList(Canvas c, float k, float night, RectF box0, int ink, int dim) {
        fill.setColor(mix(0xFFFFFFFF, 0xFF1C1C1E, night));
        c.drawRoundRect(box0, 24 * k, 24 * k, fill);
        float x = box0.left + 26 * k, right = box0.right - 26 * k;
        Paint head = Ui.text(Ui.semibold, 22 * k, dim);
        c.drawText("Calendário", x, box0.top + 40 * k, head);
        Paint hint = Ui.text(Ui.medium, 18 * k, mix(0xFFAEAEB2, 0xFF636366, night));
        String h = "↑ ↓ jogos · OK gols ou onde assistir · ← anos anteriores";
        c.drawText(h, right - hint.measureText(h), box0.top + 40 * k, hint);
        float top = box0.top + 56 * k, bottom = box0.bottom - 10 * k, rowH = 52 * k, secH = 36 * k;
        // where each item sits in the list (sections are labels between the rows)
        int n = teamSeq.size();
        float[] at = new float[n];
        float y = 0, focusTop = 0, focusBottom = 0;
        int lastKind = -1;
        for (int i = 1; i < n; i++) {
            Football.Game g = teamSeq.get(i);
            int kind = g.status == Football.FINISHED ? 1 : 0;
            if (kind != lastKind) {
                y += secH;
                lastKind = kind;
            }
            at[i] = y;
            if (i == teamFocus) {
                focusTop = y - (kind != (i > 1 ? (teamSeq.get(i - 1).status == Football.FINISHED ? 1 : 0) : -1) ? secH : 0);
                focusBottom = y + rowH;
            }
            y += rowH;
        }
        float view = bottom - top;
        if (teamFocus <= 1) teamScroll = 0;
        else if (focusTop < teamScroll) teamScroll = focusTop;
        else if (focusBottom > teamScroll + view) teamScroll = focusBottom - view;
        c.save();
        c.clipRect(box0.left, top, box0.right, bottom);
        // The sections as pills: "A seguir" in blue, "Resultados" in grey
        Paint sec = Ui.text(Ui.semibold, 16 * k, 0xFFFFFFFF);
        sec.setLetterSpacing(0.1f);
        lastKind = -1;
        for (int i = 1; i < n; i++) {
            Football.Game g = teamSeq.get(i);
            int kind = g.status == Football.FINISHED ? 1 : 0;
            float ry = top + at[i] - teamScroll;
            if (kind != lastKind) {
                lastKind = kind;
                String label = kind == 1 ? "RESULTADOS" : "A SEGUIR";
                int col = kind == 1 ? mix(DIM, 0xFF98989D, night) : 0xFF0A84FF;
                float pw = sec.measureText(label) + 24 * k, ph = 26 * k, py = ry - secH + 4 * k;
                fill.setColor(Ui.alpha(col, 0.14f));
                pickLine.set(x - 4 * k, py, x - 4 * k + pw, py + ph);
                c.drawRoundRect(pickLine, ph / 2, ph / 2, fill);
                sec.setColor(col);
                c.drawText(label, x + 8 * k, py + ph / 2 + Ui.halfCap(sec), sec);
            }
            if (ry + rowH < top || ry > bottom) continue;
            boolean on = active && i == teamFocus;
            if (on) {
                pickLine.set(x - 14 * k, ry + 2 * k, right + 14 * k, ry + rowH - 2 * k);
                fill.setColor(mix(0xFFE5E5EA, 0xFF3A3A3C, night));
                c.drawRoundRect(pickLine, 14 * k, 14 * k, fill);
            }
            teamRow(c, k, night, g, x, right, ry, rowH, ink, dim);
        }
        c.restore();
        if (n <= 1) {
            meta.setColor(dim);
            c.drawText("Sem outros jogos para mostrar ainda.", x, top + 40 * k, meta);
        }
    }

    /** One game in the list: date, the clubs with the score, V/E/D, and where to watch or the goals. */
    private void teamRow(Canvas c, float k, float night, Football.Game g, float x, float right, float y, float h, int ink, int dim) {
        Paint d1 = Ui.text(Ui.semibold, 20 * k, ink), d2 = Ui.text(Ui.medium, 16 * k, dim);
        String date = shortDate(g.date).replace(".,", "").replace(".", "") + " · " + clock(g);
        c.drawText(ellipsize(date, d1, 220 * k), x, y + 24 * k, d1);
        c.drawText(ellipsize(g.competition, d2, 220 * k), x, y + 44 * k, d2);
        float mid = x + 230 * k + (right - x - 230 * k - 250 * k) / 2, cy = y + h / 2, cs = 34 * k;
        boolean flaHome = g.home.contains(Football.TEAM);
        String homeLogo = g.homeLogo.isEmpty() && flaHome ? Football.FLAMENGO_LOGO : g.homeLogo;
        String awayLogo = g.awayLogo.isEmpty() && !flaHome ? Football.FLAMENGO_LOGO : g.awayLogo;
        boolean scored = g.homeGoals >= 0 && g.awayGoals >= 0 && g.status != Football.UPCOMING;
        String vs = scored ? g.homeGoals + " × " + g.awayGoals : "×";
        Paint sp = Ui.text(scored ? Ui.semibold : Ui.light, 26 * k, scored ? ink : dim);
        float half = 62 * k;
        c.drawText(vs, mid - sp.measureText(vs) / 2, cy + Ui.halfCap(sp), sp);
        crest(c, mid - half - cs / 2, cy, cs, homeLogo, Crests.SMALL);
        crest(c, mid + half + cs / 2 + (g.status == Football.FINISHED ? 46 * k : 0), cy, cs, awayLogo, Crests.SMALL);
        if (g.status == Football.FINISHED) resultDot(c, k, mid + half + 18 * k, cy, 30 * k, result(g), night);
        Paint nm = Ui.text(Ui.semibold, 24 * k, ink);
        float nw = 230 * k;
        String hs = ellipsize(g.home, nm, nw), as = ellipsize(g.away, nm, nw);
        c.drawText(hs, mid - half - cs - 12 * k - nm.measureText(hs), cy + Ui.halfCap(nm), nm);
        c.drawText(as, mid + half + cs + 12 * k + (g.status == Football.FINISHED ? 46 * k : 0), cy + Ui.halfCap(nm), nm);
        String act = g.status == Football.FINISHED ? "▶ Gols no YouTube" : g.broadcast.isEmpty() ? "Transmissão a confirmar" : Football.shortBroadcast(g.broadcast);
        Paint ap = Ui.text(Ui.semibold, 18 * k, g.status == Football.FINISHED ? mix(0xFFCC0000, 0xFFFF453A, night) : dim);
        String shown = ellipsize(act, ap, 240 * k);
        c.drawText(shown, right - ap.measureText(shown), cy + Ui.halfCap(ap), ap);
    }

    /**
     * The campaign in the next game's championship (the last one played when no game is set): the table's place, points
     * and record; in a knockout, the round and the tie; else the record in it this season.
     */
    private void drawCampaign(Canvas c, float k, float night, RectF b, Football.Game next, int ink, int dim) {
        fill.setColor(mix(0xFFFFFFFF, 0xFF1C1C1E, night));
        c.drawRoundRect(b, 24 * k, 24 * k, fill);
        String comp = next != null ? next.competition : "";
        if (comp.isEmpty()) for (int i = 1; i < teamSeq.size() && comp.isEmpty(); i++) if (teamSeq.get(i).status == Football.FINISHED) comp = teamSeq.get(i).competition;
        float x = b.left + 26 * k, right = b.right - 26 * k;
        Paint head = Ui.text(Ui.semibold, 21 * k, dim);
        c.drawText(ellipsize(comp.isEmpty() ? "Campanha" : comp + (next == null ? " · final" : ""), head, right - x), x, b.top + 40 * k, head);
        if (comp.isEmpty()) return;
        // the table, when there is one and Flamengo is in it
        Football.Standing mine = null, other = null;
        if (Football.hasTable(comp)) {
            Football.Table t = football.table(comp);
            // A fetch that failed (no network when the TV woke) is asked again a minute later, not left for good
            boolean failed = t != null && t.groups.isEmpty() && t.stale.isEmpty();
            if ((t == null && !campaignAsked.equals(comp)) || (failed && System.currentTimeMillis() - campaignAskedAt > 60_000L)) {
                campaignAsked = comp;
                campaignAskedAt = System.currentTimeMillis();
                football.loadTable(comp, new Runnable() { @Override public void run() { host.redraw(); } });
            }
            // Until the table comes, nothing: the record of the few games kept here ("3V 3E, 6 jogos") isn't the season's
            if (t == null || failed) {
                Paint small = Ui.text(Ui.medium, 19 * k, dim);
                c.drawText(t == null ? "Carregando a tabela…" : "Tabela indisponível agora", x, b.top + 110 * k, small);
                return;
            }
            if (t != null) for (List<Football.Standing> grp : t.groups) for (Football.Standing st : grp) if (st.team.contains(Football.TEAM)) {
                mine = st;
                other = grp.size() > 1 ? grp.get(st.rank == 1 ? 1 : 0) : null;
            }
        }
        if (mine != null) {
            Paint rank = Ui.text(Ui.semibold, 84 * k, mix(0xFFC8102E, 0xFFFF453A, night));
            String rs = mine.rank + "º";
            c.drawText(rs, x, b.top + 128 * k, rank);
            float tx = x + rank.measureText(rs) + 16 * k;
            Paint pts = Ui.text(Ui.semibold, 26 * k, ink), small = Ui.text(Ui.medium, 18 * k, dim);
            c.drawText(mine.points + " pontos", tx, b.top + 94 * k, pts);
            String gapText = other == null ? mine.played + " jogos"
                    : mine.rank == 1 ? mine.played + " jogos · " + Math.max(0, mine.points - other.points) + " pts à frente do 2º"
                    : mine.played + " jogos · " + Math.max(0, other.points - mine.points) + " pts atrás do líder";
            c.drawText(ellipsize(gapText, small, right - tx), tx, b.top + 124 * k, small);
            fill.setColor(mix(0xFFE5E5EA, 0xFF3A3A3C, night));
            c.drawRect(x, b.top + 150 * k, right, b.top + 151.5f * k, fill);
            String[] vals = {String.valueOf(mine.win), String.valueOf(mine.draw), String.valueOf(mine.loss), (mine.diff > 0 ? "+" : "") + mine.diff};
            String[] labels = {"vitórias", "empates", "derrotas", "saldo"};
            float colW = (right - x) / 4;
            for (int i = 0; i < 4; i++) {
                int col = i == 3 ? (mine.diff > 0 ? mix(WIN, 0xFF30D158, night) : mine.diff < 0 ? mix(LOSS, 0xFFFF453A, night) : ink) : ink;
                Paint v = Ui.text(Ui.semibold, 30 * k, col);
                float cx = x + colW * i + colW / 2;
                c.drawText(vals[i], cx - v.measureText(vals[i]) / 2, b.top + 192 * k, v);
                c.drawText(labels[i], cx - small.measureText(labels[i]) / 2, b.top + 218 * k, small);
            }
            return;
        }
        // a knockout: the round and the tie
        if (Football.hasBracket(comp)) {
            Football.Bracket br = football.bracket(comp);
            if (br == null && !campaignAsked.equals(comp)) {
                campaignAsked = comp;
                football.loadBracket(comp, new Runnable() { @Override public void run() { host.redraw(); } });
            }
            if (br != null) {
                for (int r = br.rounds.size() - 1; r >= 0; r--) for (Football.Tie tie : br.rounds.get(r)) {
                    if (!tie.teamA.contains(Football.TEAM) && !tie.teamB.contains(Football.TEAM)) continue;
                    Paint round = Ui.text(Ui.semibold, 38 * k, ink), small = Ui.text(Ui.medium, 19 * k, dim);
                    c.drawText(ellipsize(br.names.get(r), round, right - x), x, b.top + 96 * k, round);
                    String vs = tie.teamA + (tie.aggA >= 0 ? " " + tie.aggA + " × " + tie.aggB + " " : " × ") + tie.teamB;
                    Paint ties = Ui.text(Ui.semibold, 22 * k, ink);
                    c.drawText(ellipsize(vs, ties, right - x), x, b.top + 138 * k, ties);
                    for (int l = 0; l < Math.min(2, tie.legs.size()); l++) c.drawText(ellipsize(tie.legs.get(l), small, right - x), x, b.top + (172 + 26 * l) * k, small);
                    return;
                }
            }
        }
        // else: the record in it this season
        int w = 0, d = 0, l = 0;
        for (int i = 1; i < teamSeq.size(); i++) {
            Football.Game g = teamSeq.get(i);
            if (g.status != Football.FINISHED || !g.competition.equals(comp)) continue;
            char r = result(g);
            if (r == 'V') w++; else if (r == 'E') d++; else if (r == 'D') l++;
        }
        Paint v = Ui.text(Ui.semibold, 44 * k, ink), small = Ui.text(Ui.medium, 19 * k, dim);
        String rec = w + "V " + d + "E " + l + "D";
        c.drawText(rec, x, b.top + 110 * k, v);
        c.drawText((w + d + l) == 0 ? "a estreia é o próximo jogo" : (w + d + l) + (w + d + l == 1 ? " jogo nesta temporada" : " jogos nesta temporada"), x, b.top + 146 * k, small);
    }

    /** The last five results in every championship, oldest to latest, and the points they made. */
    private void drawForm(Canvas c, float k, float night, RectF b, int ink, int dim) {
        fill.setColor(mix(0xFFFFFFFF, 0xFF1C1C1E, night));
        c.drawRoundRect(b, 24 * k, 24 * k, fill);
        float x = b.left + 26 * k, right = b.right - 26 * k;
        Paint head = Ui.text(Ui.semibold, 21 * k, dim);
        c.drawText("Últimos 5 jogos", x, b.top + 40 * k, head);
        List<Football.Game> last = new ArrayList<>();
        for (int i = 1; i < teamSeq.size() && last.size() < 5; i++) if (teamSeq.get(i).status == Football.FINISHED && result(teamSeq.get(i)) != ' ') last.add(0, teamSeq.get(i));
        if (last.isEmpty()) return;
        float size = 54 * k, step = size + 14 * k, cy = b.top + 92 * k;
        int pts = 0, w = 0, d = 0;
        StringBuilder who = new StringBuilder();
        for (int i = 0; i < last.size(); i++) {
            char r = result(last.get(i));
            resultDot(c, k, x + size / 2 + step * i, cy, size, r, night);
            if (r == 'V') { pts += 3; w++; } else if (r == 'E') { pts += 1; d++; }
            who.append(i == 0 ? "" : ", ").append(opponent(last.get(i)));
        }
        // The opponents, on as many as two lines (one cut the fifth name short)
        Paint small = Ui.text(Ui.medium, 17 * k, dim);
        String[] names = who.toString().split(", ");
        StringBuilder line1 = new StringBuilder(), line2 = new StringBuilder();
        for (String nm : names) {
            String add = (line1.length() == 0 ? "" : ", ") + nm;
            if (line2.length() == 0 && small.measureText(line1 + add + ",") <= right - x) line1.append(add);
            else line2.append(line2.length() == 0 ? "" : ", ").append(nm);
        }
        if (line2.length() > 0) line1.append(",");
        float ny = cy + size / 2 + 30 * k;
        c.drawText(line1.toString(), x, ny, small);
        if (line2.length() > 0) {
            ny += 24 * k;
            c.drawText(ellipsize(line2.toString(), small, right - x), x, ny, small);
        }
        int col = pts * 3 >= last.size() * 3 * 2 ? mix(WIN, 0xFF30D158, night) : pts * 3 >= last.size() * 3 ? ink : mix(LOSS, 0xFFFF453A, night);
        Paint sum = Ui.text(Ui.semibold, 20 * k, col);
        int l = last.size() - w - d;
        String line = w + (w == 1 ? " vitória" : " vitórias") + (d > 0 ? ", " + d + (d == 1 ? " empate" : " empates") : "") + (l > 0 ? ", " + l + (l == 1 ? " derrota" : " derrotas") : "")
                + " · " + pts + " de " + last.size() * 3 + " pontos";
        c.drawText(ellipsize(line, sum, right - x), x, ny + 34 * k, sum);
    }

    private void drawCalendar(Canvas c, float k, float night, RectF area, int ink, int dim) {
        ink = mix(INK, WHITE, night);
        dim = mix(DIM, 0xFF98989D, night);
        RectF panel = pickPanel;
        float w = 1500 * k, h = area.height() + 8 * k;
        panel.set(area.centerX() - w / 2, area.top - 6 * k, area.centerX() + w / 2, area.top - 6 * k + h);
        fill.setColor(mix(0xFFFFFFFF, 0xFF1C1C1E, night));
        c.drawRoundRect(panel, 26 * k, 26 * k, fill);
        RectF art = new RectF(panel.left, panel.top, panel.left + 420 * k, panel.bottom);
        drawArt(c, k, art, 26 * k, true);
        float x = art.right + 44 * k, right = panel.right - 40 * k;
        title.setColor(ink);
        c.drawText("Flamengo", x, panel.top + 76 * k, title);
        float rowH = 84 * k, listTop = panel.top + 110 * k;
        c.save();
        c.clipRect(x - 20 * k, listTop, panel.right, listTop + rowH * CAL_VISIBLE);
        for (int i = 0; i < cal.size(); i++) {
            float y = listTop + (i - calScroll.value) * rowH;
            if (y + rowH < listTop || y > listTop + rowH * CAL_VISIBLE) continue;
            Football.Game g = cal.get(i);
            if (i == calFocus) {
                pickLine.set(x - 20 * k, y + 2 * k, panel.right - 20 * k, y + rowH - 2 * k);
                fill.setColor(mix(0xFFE5E5EA, 0xFF3A3A3C, night));
                c.drawRoundRect(pickLine, 14 * k, 14 * k, fill);
            }
            calRow(c, k, g, x, right, y, i == calFocus, ink, dim, shortDate(g.date) + " · " + clock(g) + " · " + g.competition);
        }
        c.restore();
        if (cal.isEmpty()) {
            meta.setColor(dim);
            c.drawText("Sem jogos para mostrar ainda.", x, listTop + 40 * k, meta);
        }
        meta.setColor(dim);
        c.drawText("↑ ↓ navegar · OK abre o app se disponível · ← anos anteriores · Voltar fecha", x, panel.bottom - 28 * k, meta);
    }

    /** One game of the calendar or the history: the line of `head` and where to watch (or the highlights) above, the teams and the score below. */
    private void calRow(Canvas c, float k, Football.Game g, float x, float right, float y, boolean focused, int ink, int dim, String head) {
        boolean live = g.status == Football.LIVE;
        // Both crests first (Flamengo's own when the list has none), then the text after them.
        boolean flaHome = g.home.contains(Football.TEAM);
        String homeLogo = g.homeLogo.isEmpty() && flaHome ? Football.FLAMENGO_LOGO : g.homeLogo;
        String awayLogo = g.awayLogo.isEmpty() && !flaHome ? Football.FLAMENGO_LOGO : g.awayLogo;
        String where = g.status == Football.FINISHED ? "▶ Gols no YouTube" : g.broadcast.isEmpty() ? "Transmissão não informada" : "Onde assistir: " + Football.shortBroadcast(g.broadcast);
        float whereW = Math.min(meta.measureText(where), 430 * k);
        meta.setColor(live ? ink : dim);
        c.drawText(ellipsize(head, meta, right - x - whereW - 24 * k), x, y + 30 * k, meta);
        meta.setColor(dim);
        drawWhere(c, k, where, right, y + 30 * k, 430 * k, meta, focused);
        // Second line like the Futebol list: home name, its crest, the score, the away crest, away name.
        float cx = x + (right - x) / 2, gap = 52 * k, size = 40 * k, base = y + 70 * k;
        crest(c, cx - gap - size / 2, base - 10 * k, size, homeLogo, Crests.SMALL);
        crest(c, cx + gap + size / 2, base - 10 * k, size, awayLogo, Crests.SMALL);
        name.setColor(ink);
        drawTeamName(c, k, g.home, cx - gap - size - 12 * k, base, 330 * k, true);
        drawTeamName(c, k, g.away, cx + gap + size + 12 * k, base, 330 * k, false);
        boolean scored = g.homeGoals >= 0 && g.awayGoals >= 0 && g.status != Football.UPCOMING && !(live && football.scoresOld());
        String mid = scored ? g.homeGoals + " x " + g.awayGoals : "x";
        name.setColor(scored ? ink : dim);
        c.drawText(mid, cx - name.measureText(mid) / 2, base, name);
        name.setColor(ink);
    }

    /** "12/11/2022" for "2022-11-12". */
    private static String fullDate(String date) {
        return date.length() == 10 ? date.substring(8) + "/" + date.substring(5, 7) + "/" + date.substring(0, 4) : date;
    }

    /** "38 jogos · 21V 9E 8D": the year's record, Flamengo's side. */
    private static String record(List<Football.Game> games) {
        int w = 0, d = 0, l = 0;
        for (Football.Game g : games) {
            boolean home = g.home.contains(Football.TEAM);
            int mine = home ? g.homeGoals : g.awayGoals, theirs = home ? g.awayGoals : g.homeGoals;
            if (mine > theirs) w++; else if (mine == theirs) d++; else l++;
        }
        return games.size() + (games.size() == 1 ? " jogo" : " jogos") + " · " + w + "V " + d + "E " + l + "D";
    }

    private void drawHistory(Canvas c, float k, float night, RectF area, int ink, int dim) {
        RectF panel = pickPanel, line = pickLine;
        float w = 1500 * k, h = area.height() + 8 * k;
        panel.set(area.centerX() - w / 2, area.top - 6 * k, area.centerX() + w / 2, area.top - 6 * k + h);
        fill.setColor(mix(0xFFFFFFFF, 0xFF1C1C1E, night));
        c.drawRoundRect(panel, 26 * k, 26 * k, fill);
        RectF art = new RectF(panel.left, panel.top, panel.left + 420 * k, panel.bottom);
        drawArt(c, k, art, 26 * k, true);
        float x = art.right + 44 * k, right = panel.right - 40 * k;
        title.setColor(ink);
        c.drawText("Histórico", x, panel.top + 76 * k, title);
        // The search button, at the right of the heading
        String label = "Buscar";
        float bw = 190 * k, bh = 60 * k, bx = right - bw, by = panel.top + 36 * k;
        boolean searchFocus = hFocus < 0;
        line.set(bx, by, bx + bw, by + bh);
        fill.setColor(searchFocus ? 0xFF0A84FF : mix(0xFFE5E5EA, 0xFF3A3A3C, night));
        c.drawRoundRect(line, bh / 2, bh / 2, fill);
        strong.setColor(searchFocus ? 0xFFFFFFFF : ink);
        drawLens(c, k, bx + 24 * k, by + bh / 2, searchFocus ? 0xFFFFFFFF : ink);
        c.drawText(label, bx + 64 * k, by + bh / 2 + Ui.halfCap(strong), strong);
        float listTop = panel.top + 104 * k, listH = panel.bottom - 56 * k - listTop;
        histViewH = listH / k;
        float maxScroll = Math.max(0, (hrows.isEmpty() ? 0 : hrows.get(hrows.size() - 1).top + hrows.get(hrows.size() - 1).height) - histViewH);
        if (histScroll.target > maxScroll) histScroll.target = maxScroll;
        c.save();
        c.clipRect(x - 20 * k, listTop, panel.right, listTop + listH);
        for (int i = 0; i < hrows.size(); i++) {
            HRow r = hrows.get(i);
            float y = listTop + (r.top - histScroll.value) * k, rh = r.height * k;
            if (y + rh < listTop || y > listTop + listH) continue;
            boolean on = i == hFocus;
            if (on && r.type != H_COMP) {
                line.set(x - 20 * k, y + 2 * k, panel.right - 20 * k, y + rh - 2 * k);
                fill.setColor(mix(0xFFE5E5EA, 0xFF3A3A3C, night));
                c.drawRoundRect(line, 14 * k, 14 * k, fill);
            }
            if (r.type == H_YEAR) {
                boolean open = openYears.contains(r.year);
                strong.setColor(ink);
                float base = y + rh / 2 + Ui.halfCap(strong);
                c.drawText((open ? "▾  " : "▸  ") + r.year, x, base, strong);
                String info;
                if (football.seasonBusy(r.year) && r.count < 0) info = "carregando…";
                else if (r.count < 0) info = open ? "sem conexão" : "";
                else info = r.count == 0 ? "sem jogos" : record(football.season(r.year));
                meta.setColor(dim);
                c.drawText(info, right - meta.measureText(info), base, meta);
            } else if (r.type == H_COMP) {
                float bs = badge(c, k, r.text, x + 24 * k, y + rh / 2 + 6 * k, 36 * k, night > 0.5f);
                comp.setColor(dim);
                String text = r.text + " · " + r.count;
                c.drawText(ellipsize(text, comp, right - x - 80 * k), x + 24 * k + (bs > 0 ? bs + 12 * k : 0), y + rh / 2 + 6 * k + Ui.halfCap(comp), comp);
            } else {
                calRow(c, k, r.game, x, right, y, on, ink, dim, fullDate(r.game.date) + " · " + clock(r.game));
            }
        }
        c.restore();
        meta.setColor(dim);
        c.drawText("↑ ↓ navegar · OK abre o ano ou os gols no YouTube · Voltar fecha", x, panel.bottom - 22 * k, meta);
    }

    // MARK: - Picker

    private void drawPicker(Canvas c, float k, float night, RectF area, int ink, int dim) {
        float w = 980 * k, rowH = 60 * k;
        float h = rowH * PICK_VISIBLE + 130 * k;
        RectF panel = pickPanel, line = pickLine, check = pickCheck;
        panel.set(area.centerX() - w / 2, area.top - 6 * k, area.centerX() + w / 2, area.top - 6 * k + h);
        fill.setColor(mix(0xFFFFFFFF, 0xFF1C1C1E, night));
        c.drawRoundRect(panel, 26 * k, 26 * k, fill);
        header.setColor(ink);
        c.drawText("Campeonatos", panel.left + 36 * k, panel.top + 56 * k, header);
        meta.setColor(dim);
        String info = pickSet.size() + " de " + pickList.size();
        c.drawText(info, panel.right - 36 * k - meta.measureText(info), panel.top + 54 * k, meta);
        float listTop = panel.top + 80 * k;
        c.save();
        c.clipRect(panel.left, listTop, panel.right, listTop + rowH * PICK_VISIBLE);
        int n = pickList.size() + 2;
        for (int i = 0; i < n; i++) {
            float y = listTop + (i - pickScroll.value) * rowH;
            if (y + rowH < listTop || y > listTop + rowH * PICK_VISIBLE) continue;
            boolean f = i == pickFocus;
            if (f) {
                line.set(panel.left + 16 * k, y + 4 * k, panel.right - 16 * k, y + rowH - 4 * k);
                fill.setColor(mix(0xFFE5E5EA, 0xFF3A3A3C, night));
                c.drawRoundRect(line, 14 * k, 14 * k, fill);
            }
            String label = i == 0 ? "Todos os campeonatos" : i == 1 ? "Só os recomendados" : pickList.get(i - 2);
            boolean on = i >= 2 && pickSet.contains(pickList.get(i - 2));
            strong.setColor(ink);
            float base = y + rowH / 2 + Ui.halfCap(strong);
            if (i < 2) {
                c.drawText(label, panel.left + 40 * k, base, strong);
                continue;
            }
            check.set(panel.left + 40 * k, y + rowH / 2 - 14 * k, panel.left + 68 * k, y + rowH / 2 + 14 * k);
            fill.setColor(on ? 0xFF30D158 : mix(0xFFD1D1D6, 0xFF48484A, night));
            c.drawRoundRect(check, 7 * k, 7 * k, fill);
            if (on) {
                fill.setColor(0xFFFFFFFF);
                fill.setStrokeWidth(4 * k);
                fill.setStyle(Paint.Style.STROKE);
                triangle.reset();
                triangle.moveTo(check.left + 6 * k, check.centerY());
                triangle.lineTo(check.left + 12 * k, check.centerY() + 7 * k);
                triangle.lineTo(check.right - 5 * k, check.top + 7 * k);
                c.drawPath(triangle, fill);
                fill.setStyle(Paint.Style.FILL);
            }
            float bw = badge(c, k, label, panel.left + 92 * k, y + rowH / 2, 36 * k, night > 0.5f);
            float slot = Math.max(bw, 36 * k) + 14 * k;      // the names line up, with or without a picture
            boolean fresh = Football.undecided(pickList.get(i - 2));      // never explicitly turned on or off
            String since = Football.firstSeen(pickList.get(i - 2));
            float tagW = 0;
            if (fresh || since != null) {
                String day = since == null ? "" : since.substring(8) + "/" + since.substring(5, 7);
                String tag = !fresh ? "desde " + day : since == null ? "NOVO" : "NOVO · " + day;
                tagW = meta.measureText(tag) + 24 * k;
                meta.setColor(0xFF0A84FF);
                c.drawText(tag, panel.right - 36 * k - meta.measureText(tag), base, meta);
            }
            c.drawText(ellipsize(label, strong, 780 * k - slot - tagW), panel.left + 92 * k + slot, base, strong);
        }
        c.restore();
        meta.setColor(dim);
        String back = "OK marca ou desmarca · NOVO = ainda desligado · Voltar conclui";
        c.drawText(back, panel.centerX() - meta.measureText(back) / 2, panel.bottom - 26 * k, meta);
    }
}
