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
 * The "Futebol" tab of the home screen: the day's games like Sofascore, grouped into live, upcoming and finished (each
 * group opens and closes with OK) and, inside each, by competition with its flag. Each game has both crests, the score,
 * the scorers with their minute and the channel that shows it; OK on a game opens the channel's app on the TV. The first
 * row opens the list of competitions to show.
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

    private static final int FILTER = 0, HEADER = 1, GAME = 2, NOTE = 3, COMP = 4, SEARCH = 6, DAY = 7;
    private static final int LIVE_GROUP = 0, NEXT_GROUP = 1, DONE_GROUP = 2, TOMORROW_GROUP = 3, PAST_GROUP = 4, AHEAD_GROUP = 5;
    private static final float COMP_ROW_H = 92, BADGE = 72, DAY_H = 56, SEARCH_W = 84, SEARCH_GAP = 20, MODE_W = 270;   // a competition's row in the games list, and its flag or symbol
    /** The stars of the games playing now in a table: one color per game, none of them the zones' red or green. */
    private static final int[] PAIR_COLORS = {0xFFFF9F0A, 0xFFBF5AF2, 0xFF32ADE6, 0xFFFF2D95, 0xFFFFD60A, 0xFFA2845E};
    private static final float FILTER_H = 56, HEADER_H = 60, GAME_H = 96, NOTE_H = 60, COMP_H = 50;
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

        boolean focusable() {
            return type == FILTER || type == HEADER || type == DAY || type == GAME || type == COMP;
        }
    }

    private final Context context;
    private final Football football;
    private final Host host;
    private final List<Row> rows = new ArrayList<>();
    private final boolean[] collapsed = {false, false, true, false, true, true};   // live, today, finished, tomorrow, the past days, the days ahead
    /** The competitions opened or closed by hand (group + "|" + date + "|" + competition); the rest follow addComp's default. */
    private final java.util.Map<String, Boolean> compOpen = new java.util.HashMap<>();
    private boolean onCompBtn;     // the focus is on a competition's "Tabela" or "Chaveamento" button, right of its title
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
    private boolean bracketMode, bracketOpened;    // the open window is a cup's bracket: Left and Right change the round
    private int bracketRound;
    private final android.os.Handler tableTick = new android.os.Handler(android.os.Looper.getMainLooper());
    private final Runnable tableRefresh = new Runnable() {
        @Override public void run() {
            if (!table) return;
            Runnable redraw = new Runnable() {
                @Override public void run() { host.redraw(); }
            };
            if (bracketMode) football.loadBracket(tableComp, redraw); else football.loadTable(tableComp, redraw);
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

    FootballPanel(Context context, Football football, Host host) {
        this.context = context;
        this.football = football;
        this.host = host;
        byTime = Prefs.footballByTime();
        Crests.listener = host::redraw;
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
        int picked = 0;
        List<String> comps = football.competitions();
        for (String c : comps) if (Football.selected(c)) picked++;
        f.text = favsOn ? favs.size() + (favs.size() == 1 ? " time marcado" : " times marcados") : picked + " de " + comps.size() + " campeonatos";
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
            "MLS", "AFC Champions League", "Eurocopa", "Copa América", "Copa Africana de Nações", "Copa do Rei", "Copa da Alemanha", "Copa da Inglaterra",
            "UEFA Nations League - A"};
    static {
        java.util.Arrays.sort(MENU, Football.LIST_ORDER);
    }
    private boolean darkMode;      // set by draw(): the symbols have a dark version

    /** Whether Left and Right mean something here (HomeView otherwise keeps them for itself): on the "Campeonatos" row. */
    boolean wantsSideways() {
        if (focus < 0 || focus >= rows.size()) return false;
        Row r = rows.get(focus);
        return r.type == FILTER || r.type == COMP && r.linked;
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
        if (picker) return movePicker(dy);
        if (dx != 0) {      // on the "Campeonatos" row, Left and Right go between it, the mode button and the search button
            if (!wantsSideways()) return STAY;
            if (rows.get(focus).type == COMP) {      // a competition's title and its table's button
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
                bracketMode = phaseBtn == 1;
                bracketOpened = false;
                tableFocus = 0;
                tableTop = 0;
                tableTick.removeCallbacks(tableRefresh);
                tableTick.post(tableRefresh);
                host.redraw();
            }
            return;
        }
        if (searching) {
            pressSearch();
            return;
        }
        if (picker) {
            togglePick();
            return;
        }
        if (focus < 0 || focus >= rows.size()) return;
        Row r = rows.get(focus);
        switch (r.type) {
            case FILTER:
                if (onSearch) {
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
                String key = r.group + "|" + r.date;
                if (!openDays.remove(key)) openDays.add(key);
                rebuild();
                break;
            case HEADER:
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
            default:
                break;
        }
    }

    boolean back() {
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
        if (!picker) return false;
        picker = false;
        rebuild();
        return true;
    }

    /** Closes every window on top of the list (table, search, menu...): the Home button. */
    void closeWindows() {
        for (int guard = 0; guard < 8 && pickerOpen(); guard++) if (!back()) break;
        tableTick.removeCallbacks(tableRefresh);
    }

    boolean pickerOpen() {
        return menu || picker || choosing || searching || table;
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
        onPhase = false;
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

    private boolean hasBothPhases() {
        return Football.hasTable(tableComp) && Football.hasBracket(tableComp);
    }

    /** Left and Right on the phase buttons; Down goes back to the list; Up from the first club or tie reaches them. */
    private int movePhase(int dx, int dy) {
        if (onPhase) {
            if (dx != 0) {
                int to = Math.max(0, Math.min(1, phaseBtn + (dx > 0 ? 1 : -1)));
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
            phaseBtn = bracketMode ? 1 : 0;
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
        String[] labels = {serieB || mexico ? "Classificação" : first, serieB ? "Playoff" : mexico ? "Liguilla" : "Mata-mata"};
        RectF pill = pickLine;
        float h = 52 * k, gap = 12 * k;
        for (int i = 0; i < 2; i++) {
            float w = strong.measureText(labels[i]) * 0.8f + 44 * k;
            boolean current = (i == 1) == bracketMode;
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
        int phase = movePhase(dx, dy);
        if (phase >= 0) return phase;
        if (bracketMode) return moveBracket(dx, dy);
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

    /** The table over the whole screen: points first, a league's clubs on two sheets side by side, the zones' colors and a mark on the clubs playing now or today. */
    private void drawTable(Canvas c, float k, float night, RectF area, int ink, int dim) {
        if (bracketMode) {
            drawBracket(c, k, night, area, ink, dim);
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
            hint = (quad ? "↑ ↓ ← → clubes e grupos" : (split ? "↑ ↓ clubes · ← → folhas" : "↑ ↓ clubes") + (t.groups.size() > 1 ? " e grupos" : "")) + (hasBothPhases() ? " · ↑ fase" : "") + " · Voltar fecha";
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
        runSearch();
        host.redraw();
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
                if (line instanceof Football.Game) openChannel((Football.Game) line);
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
        for (Football.Game g : football.games()) {
            if (nameMatches(Football.plain(g.home), words) || nameMatches(Football.plain(g.away), words)) found.add(g);
        }
        Collections.sort(found, new Comparator<Football.Game>() {
            @Override public int compare(Football.Game a, Football.Game b) {
                int ra = rank(a), rb = rank(b);
                if (ra != rb) return Integer.compare(ra, rb);
                // grouped by day, then by competition, then by kickoff
                int d = ra == 2 ? b.date.compareTo(a.date) : a.date.compareTo(b.date);
                if (d != 0 && ra != 0) return d;
                d = Integer.compare(Football.order(a.competition), Football.order(b.competition));
                if (d != 0) return d;
                d = a.competition.compareToIgnoreCase(b.competition);
                if (d != 0) return d;
                return ra == 2 ? Long.compare(b.start, a.start) : Long.compare(a.start, b.start);
            }
            private int rank(Football.Game g) {
                return g.status == Football.LIVE ? 0 : g.status == Football.FINISHED ? 2 : 1;
            }
        });
        narrowToClub(words);
        while (found.size() > RESULT_MAX) found.remove(found.size() - 1);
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

    /** The results list: a heading each time the day or the competition changes ("Hoje  01/11  ·  Campeonato Inglês"). */
    private void buildSearchLines() {
        searchLines.clear();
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
        return table;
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
        List<Object> lines = searchLines;
        resultFocus = Math.max(0, Math.min(resultFocus, lines.size() - 1));
        if (!lines.isEmpty()) {
            int focusRow = resultFocus;
            if (focusRow > 0 && lines.get(focusRow - 1) instanceof Heading) focusRow--;      // show the heading above its first game
            if (focusRow < resultTop) resultTop = focusRow;
            if (resultFocus >= resultTop + visible) resultTop = resultFocus - visible + 1;
        }
        resultTop = Math.max(0, Math.min(resultTop, Math.max(0, lines.size() - visible)));
        meta.setColor(dim);
        String count = query.isEmpty() ? "Os jogos do clube aparecem aqui"
                : found.isEmpty() ? "Nenhum jogo encontrado" : found.size() + (found.size() == 1 ? " jogo" : " jogos");
        c.drawText(count, rx, panel.top + 62 * k, meta);
        float listTop = panel.top + 84 * k + clubsH;
        if (showClubs) drawClubs(c, k, night, rx, panel.top + 84 * k, rw, ink, dim);
        for (int row = resultTop; row < Math.min(lines.size(), resultTop + visible); row++) {
            float y = listTop + (row - resultTop) * rowH;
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
            String when = live ? "Ao vivo" : clock(g);
            meta.setColor(on ? 0xDDFFFFFF : live ? ink : dim);
            String detail = when + (g.round.isEmpty() ? "" : " · " + g.round);
            c.drawText(ellipsize(detail, meta, rw - 32 * k), rx + 20 * k, y + 32 * k, meta);
            String score = g.homeGoals >= 0 && g.awayGoals >= 0 && g.status != Football.UPCOMING ? g.homeGoals + " x " + g.awayGoals : "x";
            name.setColor(on ? 0xFFFFFFFF : ink);
            name.setTextSize(28 * k);
            String line = g.home + "  " + score + "  " + g.away;
            c.drawText(ellipsize(line, name, rw - 32 * k), rx + 20 * k, y + 66 * k, name);
        }
        meta.setColor(dim);
        String hint = inResults && onClubs ? "← → clube · OK marca ou tira a ★ (Meus times) · ↓ jogos · Voltar fecha" : inResults ? "↑ ↓ jogos · OK abre · ← teclado · Voltar fecha"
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
        boolean row = focused && !search && !mode && !favB && !tabB;
        float inset = r.type == DAY ? 36 * k : 0;            // a day sits a little in from the group it belongs to
        if (inset > 0) {
            box.set(x + inset, y, x + WIDTH * k, y + r.height * k);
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
            card(c, k, x, y, r.height, row, night);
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
            c.drawText(ellipsize(label, strong, 780 * k - slot), panel.left + 92 * k + slot, base, strong);
        }
        c.restore();
        meta.setColor(dim);
        String back = "OK marca ou desmarca · Voltar conclui";
        c.drawText(back, panel.centerX() - meta.measureText(back) / 2, panel.bottom - 26 * k, meta);
    }
}
