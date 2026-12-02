package io.freemytv;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffXfermode;
import android.graphics.RectF;
import android.graphics.Shader;
import android.text.TextPaint;
import android.text.TextUtils;

import java.util.ArrayList;
import java.util.List;

/**
 * The Explorar, Filmes and Séries tabs: shelves of posters (one row each, scrolling sideways), each poster with its title
 * (English first, the Portuguese one in parentheses) and the score. Up and Down change shelf, Left and Right move along
 * it, OK opens the streaming app that has the title. HomeView owns the focus zone and the frames; this class draws and
 * handles the moves, in the same 1920×1080 space as HomeView (k = width / 1920).
 */
final class TitlesPanel {
    interface Host {
        void redraw();
        void toast(String text);
        boolean open(String pkg, String uri, String label);
    }

    private static final float LABEL_H = 54, POSTER_W = 330, POSTER_H = 186, GAP = 26, ROW_H = 414, WIDTH = 1760, EDGE = 16;
    private static final float SEARCH_ROW = 56, SEARCH_ROW_SPACE = 76, SEARCH_W = 932;     // the "Buscar" row above the shelves, and the room it takes: as wide as the tabs
    private static final int INK = 0xFF1D1D1F, DIM = 0xFF6E6E73, WHITE = 0xFFF5F5F7;

    private final Context context;
    private final Catalog catalog;
    private final Host host;
    private final Spring scroll = new Spring(0.32f, 0.92f, 0);
    private final List<Spring> sideways = new ArrayList<>();
    private final List<Integer> columns = new ArrayList<>();
    private final TextPaint fit = new TextPaint();
    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint fadeTop = new Paint();
    private LinearGradient fadeTopShader;
    private float fadeTopAt;
    private final Paint fade = new Paint();       // erases the shelves' bottom edge, a little more toward the apps
    private LinearGradient fadeShader;
    private float fadeAt;
    private final Paint image = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    private final Paint rim = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path clip = new Path();
    private final RectF box = new RectF();
    private final android.graphics.Rect crop = new android.graphics.Rect();
    private Paint label, name, meta, note;
    private float paintsFor;
    private String kind = "all";
    private List<Catalog.Shelf> shelves = new ArrayList<>();
    private int row;
    private boolean active;
    private float viewH = 520;

    // Search: a lens button at the right end of the first shelf's heading; OK opens a keyboard with the results beside it
    private static final int COLS = 9, LETTERS = 36, K_SPACE = 36, K_DELETE = 37, K_CLEAR = 38, K_COUNT = 39, QUERY_MAX = 30;
    private static final int KEY_ROWS = 4, RESULT_ROW_H = 104;
    private boolean onButton, searching, inResults, looking;
    private String query = "";
    private int keyFocus, resultFocus, resultTop;
    private List<Catalog.Title> found = new ArrayList<>();
    private final android.os.Handler main = new android.os.Handler(android.os.Looper.getMainLooper());
    private final Runnable lookup = new Runnable() {
        @Override public void run() {
            catalog.search(query, new Catalog.Found() {
                @Override public void onTitles(List<Catalog.Title> titles) {
                    found = titles;
                    looking = false;
                    resultFocus = Math.max(0, Math.min(resultFocus, found.size() - 1));
                    if (found.isEmpty()) inResults = false;
                    host.redraw();
                }
            });
        }
    };

    TitlesPanel(Context context, Catalog catalog, Host host) {
        this.context = context;
        this.catalog = catalog;
        this.host = host;
        rim.setStyle(Paint.Style.STROKE);
        catalog.setListener(new Catalog.Listener() {
            @Override public void onCatalog() {
                rebuild();
            }
        });
        Crests.listener = host::redraw;
    }

    /** Shows another tab: "all" (Explorar), "movie" (Filmes) or "tv" (Séries). */
    void setKind(String kind) {
        if (kind == null) kind = "all";
        if (this.kind.equals(kind) && !shelves.isEmpty()) return;
        this.kind = kind;
        row = 0;
        scroll.snap(0);
        sideways.clear();
        columns.clear();
        rebuild();
    }

    boolean hasFocusable() {
        return !shelves.isEmpty();
    }

    /** Reads the shelves again (new ones arrived, or the saved copy was refreshed). */
    void rebuild() {
        shelves = catalog.shelves(kind);
        while (sideways.size() < shelves.size()) {
            sideways.add(new Spring(0.3f, 0.92f, 0));
            columns.add(0);
        }
        if (row >= shelves.size()) row = Math.max(0, shelves.size() - 1);
        host.redraw();
    }

    // MARK: - Focus

    void enter(boolean fromBottom) {
        if (shelves.isEmpty()) return;
        onButton = false;
        row = fromBottom ? Math.max(0, Math.min(shelves.size() - 1, Math.round((scroll.target - head()) / ROW_H))) : 0;
        reveal();
        host.redraw();
    }

    int move(int dx, int dy) {
        if (stageShow != null) return FootballPanel.STAY;
        if (choosing) {
            int next = Math.max(0, Math.min(choiceTitle.options.size() - 1, choiceFocus + dy));
            if (dy == 0 || next == choiceFocus) return FootballPanel.STAY;
            choiceFocus = next;
            host.redraw();
            return FootballPanel.MOVED;
        }
        if (searching) return moveSearch(dx, dy);
        if (shelves.isEmpty()) return FootballPanel.STAY;
        if (onButton) {      // the "Buscar" row above the first shelf: Down goes to the shelf, Up to the tabs
            if (dx != 0 || dy == 0) return FootballPanel.STAY;
            onButton = false;
            if (dy < 0) return FootballPanel.TOP;
            reveal();
            host.redraw();
            return FootballPanel.MOVED;
        }
        if (dx != 0) {
            int n = shelves.get(row).items.size();
            int next = Math.max(0, Math.min(n - 1, columns.get(row) + dx));
            if (next == columns.get(row)) return FootballPanel.STAY;
            columns.set(row, next);
            reveal();
            host.redraw();
            return FootballPanel.MOVED;
        }
        if (dy == 0) return FootballPanel.STAY;
        int next = row + dy;
        if (next < 0) {
            if (row == 0 && Recs.hasKey(context)) {     // the "Buscar" row sits between the tabs and the first shelf
                onButton = true;
                scroll.target = 0;
                host.redraw();
                return FootballPanel.MOVED;
            }
            return FootballPanel.TOP;
        }
        if (next >= shelves.size()) return catalog.loading(kind) ? FootballPanel.STAY : FootballPanel.BOTTOM;     // more shelves are coming
        row = next;
        reveal();
        host.redraw();
        return FootballPanel.MOVED;
    }

    /** The room the "Buscar" row takes above the shelves (none without a TMDB key: it can't search). */
    private float head() {
        return Recs.hasKey(context) ? SEARCH_ROW_SPACE : 0;
    }

    private void reveal() {
        float top = row == 0 ? 0 : head() + row * ROW_H;      // the first shelf keeps the "Buscar" row in view above it
        scroll.target = Math.max(0, Math.min(Math.max(0, head() + shelves.size() * ROW_H - viewH), top));
        Spring s = sideways.get(row);
        float pitch = POSTER_W + GAP, left = columns.get(row) * pitch, right = left + POSTER_W;
        if (left < s.target) s.target = left;
        else if (right > s.target + WIDTH) s.target = right - WIDTH;
        float max = Math.max(0, shelves.get(row).items.size() * pitch - GAP - WIDTH);
        s.target = Math.max(0, Math.min(max, s.target));
    }

    boolean step(float dt) {
        boolean moving = scroll.step(dt);
        for (Spring s : sideways) moving |= s.step(dt);
        return moving;
    }

    // MARK: - OK

    void activate() {
        if (stageShow != null) return;
        if (choosing) {
            pickOption();
            return;
        }
        if (searching) {
            pressSearch();
            return;
        }
        if (onButton) {
            openSearch();
            return;
        }
        if (shelves.isEmpty() || row >= shelves.size()) return;
        List<Catalog.Title> items = shelves.get(row).items;
        int col = columns.get(row);
        if (col >= items.size()) return;
        final Catalog.Title t = items.get(col);
        if (t.stage()) {       // a show at the theater: its dates and a QR code for the ticket page (the TV has no browser)
            openStage(t);
            return;
        }
        if (t.resolved) {      // a service's own shelf: its app, on the title's own page when the link is known
            launch(t);
            return;
        }
        host.toast("Procurando onde assistir…");
        catalog.where(t, new Runnable() {
            @Override public void run() {
                if (t.options.size() > 1) {     // more than one app has it: the user picks
                    choosing = true;
                    choiceTitle = t;
                    choiceFocus = 0;
                    host.redraw();
                } else {
                    launch(t);
                }
            }
        });
    }

    boolean back() {
        if (stageShow != null) {
            stageShow = null;
            host.redraw();
            return true;
        }
        if (choosing) {
            choosing = false;
            host.redraw();
            return true;
        }
        if (!searching) return false;
        searching = false;
        main.removeCallbacks(lookup);
        host.redraw();
        return true;
    }

    // MARK: - Search

    private void openSearch() {
        searching = true;
        inResults = false;
        keyFocus = 0;
        query = "";          // each search starts empty
        found = new ArrayList<>();
        resultFocus = 0;
        resultTop = 0;
        looking = false;
        main.removeCallbacks(lookup);
        host.redraw();
    }

    private static String keyLabel(int key) {
        if (key < 26) return String.valueOf((char) ('A' + key));
        if (key < LETTERS) return String.valueOf((char) ('0' + key - 26));
        return key == K_SPACE ? "espaço" : key == K_DELETE ? "apagar" : "limpar";
    }

    private void pressSearch() {
        if (inResults) {
            openResult();
            return;
        }
        if (keyFocus < LETTERS) {
            if (query.length() < QUERY_MAX) query += keyLabel(keyFocus);
        } else if (keyFocus == K_SPACE) {
            if (!query.isEmpty() && !query.endsWith(" ") && query.length() < QUERY_MAX) query += " ";
        } else if (keyFocus == K_DELETE) {
            if (!query.isEmpty()) query = query.substring(0, query.length() - 1);
        } else {
            query = "";
        }
        if (query.trim().isEmpty()) found = new ArrayList<>();
        resultFocus = 0;
        resultTop = 0;
        looking = !query.trim().isEmpty();
        main.removeCallbacks(lookup);
        main.postDelayed(lookup, query.trim().isEmpty() ? 0 : 600);      // wait for the next letter
        host.redraw();
    }

    private int moveSearch(int dx, int dy) {
        if (inResults) {
            if (dx < 0) {
                inResults = false;
                host.redraw();
                return FootballPanel.MOVED;
            }
            int next = Math.max(0, Math.min(found.size() - 1, resultFocus + dy));
            if (dy == 0 || next == resultFocus) return FootballPanel.STAY;
            resultFocus = next;
            host.redraw();
            return FootballPanel.MOVED;
        }
        boolean extra = keyFocus >= LETTERS;
        if (dx != 0) {
            if (!extra) {
                int col = keyFocus % COLS;
                if (dx > 0 && col == COLS - 1) return toResults();
                if (dx < 0 && col == 0) return FootballPanel.STAY;
                keyFocus += dx;
            } else {
                int e = keyFocus - LETTERS + dx;
                if (e > 2) return toResults();
                if (e < 0) return FootballPanel.STAY;
                keyFocus = LETTERS + e;
            }
        } else if (dy != 0) {
            if (!extra) {
                int r = keyFocus / COLS;
                if (dy < 0) {
                    if (r == 0) return FootballPanel.STAY;
                    keyFocus -= COLS;
                } else if (r == KEY_ROWS - 1) {
                    keyFocus = LETTERS + Math.min(2, (keyFocus % COLS) / 3);
                } else {
                    keyFocus += COLS;
                }
            } else {
                if (dy > 0) return FootballPanel.STAY;
                keyFocus = (KEY_ROWS - 1) * COLS + (keyFocus - LETTERS) * 3 + 1;
            }
        } else {
            return FootballPanel.STAY;
        }
        host.redraw();
        return FootballPanel.MOVED;
    }

    private int toResults() {
        if (found.isEmpty()) return FootballPanel.STAY;
        inResults = true;
        resultFocus = Math.min(resultFocus, found.size() - 1);
        host.redraw();
        return FootballPanel.MOVED;
    }

    /** Opens the title in the TV's app that streams it; else says where it is (or isn't). */
    private void openResult() {
        if (resultFocus < 0 || resultFocus >= found.size()) return;
        final Catalog.Title t = found.get(resultFocus);
        if (!t.whereKnown) host.toast("Procurando onde assistir…");
        catalog.where(t, new Runnable() {
            @Override public void run() {
                if (t.options.size() > 1) {     // more than one app has it: the user picks
                    choosing = true;
                    choiceTitle = t;
                    choiceFocus = 0;
                    host.redraw();
                } else {
                    launch(t);
                }
            }
        });
    }

    private boolean choosing;
    private Catalog.Title choiceTitle;
    private int choiceFocus;

    // A show at the theater, open over the shelves: its picture, dates and a QR code of its ticket page
    private Catalog.Title stageShow;
    private Bitmap stageQr;
    private final Paint pixels = new Paint(Paint.FILTER_BITMAP_FLAG);      // the QR code, scaled down smoothly
    private final RectF stageBox = new RectF();

    private void openStage(Catalog.Title t) {
        boolean[][] m = t.link == null ? null : QrCode.encode(t.link);
        stageQr = null;
        if (m != null) {
            // Each module 12 pixels wide: scaled down on screen it stays sharp (a one-pixel module scaled up blurs)
            int n = m.length, quiet = 4, cell = 12, side = (n + 2 * quiet) * cell;
            int[] colors = new int[side * side];
            java.util.Arrays.fill(colors, 0xFFFFFFFF);
            for (int y = 0; y < n; y++) {
                for (int x = 0; x < n; x++) {
                    if (!m[y][x]) continue;
                    for (int dy = 0; dy < cell; dy++) {
                        int at = ((y + quiet) * cell + dy) * side + (x + quiet) * cell;
                        java.util.Arrays.fill(colors, at, at + cell, 0xFF000000);
                    }
                }
            }
            stageQr = Bitmap.createBitmap(colors, side, side, Bitmap.Config.RGB_565);
        }
        stageShow = t;
        host.redraw();
    }

    /** Sets `crop` to the middle of the picture that fills a w×h box without stretching (`top` 0.5: centered; less: nearer the top). */
    private void cover(Bitmap b, float w, float h, float top) {
        float scale = Math.max(w / b.getWidth(), h / b.getHeight());
        float vw = w / scale, vh = h / scale;
        int sl = Math.round((b.getWidth() - vw) / 2), st = Math.round((b.getHeight() - vh) * top);
        crop.set(sl, st, Math.round(sl + vw), Math.round(st + vh));
    }

    /** The show's window: picture, name, dates and kind on the left; the QR code to its ticket page on the right. */
    private void drawStage(Canvas c, float k, float night, RectF area, int ink, int dim) {
        Catalog.Title t = stageShow;
        float w = 1500 * k, h = Math.min(area.height() + 8 * k, 640 * k);
        stageBox.set(area.centerX() - w / 2, area.centerY() - h / 2, area.centerX() + w / 2, area.centerY() + h / 2);
        RectF panel = stageBox;
        fill.setColor(0x99000000);
        c.drawRect(area.left - EDGE * k, area.top - EDGE * k, area.right + EDGE * k, area.bottom + EDGE * k, fill);
        fill.setColor(mix(0xFFF2F2F7, 0xFF2C2C2E, night));
        c.drawRoundRect(panel, 26 * k, 26 * k, fill);
        // The QR code, on white (a phone reads it in the dark theme too)
        float qr = Math.min(h - 120 * k, 440 * k), qx = panel.right - 44 * k - qr, qy = panel.top + 40 * k;
        box.set(qx, qy, qx + qr, qy + qr);
        fill.setColor(0xFFFFFFFF);
        c.drawRoundRect(box, 18 * k, 18 * k, fill);
        if (stageQr != null) c.drawBitmap(stageQr, null, box, pixels);
        meta.setColor(dim);
        String scan = "Aponte a câmera do celular";
        c.drawText(scan, box.centerX() - meta.measureText(scan) / 2, box.bottom + 40 * k, meta);
        // The picture
        float left = panel.left + 44 * k, ph = h - 300 * k, pw = Math.min(qx - 60 * k - left, ph * 16 / 9);      // 16:9, as the cards
        box.set(left, panel.top + 40 * k, left + pw, panel.top + 40 * k + ph);
        Bitmap b = Crests.get(context, t.posterUrl(), 360);
        if (b != null) {
            c.save();
            clip.reset();
            clip.addRoundRect(box, 16 * k, 16 * k, Path.Direction.CW);
            c.clipPath(clip);
            cover(b, box.width(), box.height(), 0.5f);
            c.drawBitmap(b, crop, box, image);
            c.restore();
        } else {
            fill.setColor(mix(0xFFDADADF, 0xFF3A3A3C, night));
            c.drawRoundRect(box, 16 * k, 16 * k, fill);
        }
        float y = box.bottom + 56 * k;
        label.setColor(ink);
        float tw = qx - 60 * k - left;      // the text may run under the whole left side
        List<String> lines = wrap(t.name, label, tw, 2);
        for (int i = 0; i < lines.size(); i++) c.drawText(lines.get(i), left, y + 42 * i * k, label);
        y += 42 * (lines.size() - 1) * k + 46 * k;
        name.setColor(ink);
        c.drawText(ellipsize(t.year + (t.where.isEmpty() ? "" : "  ·  " + t.where), name, tw), left, y, name);
        meta.setColor(dim);
        c.drawText(ellipsize("Teatro Claro Mais RJ · ingressos e horários no QR code", meta, tw), left, y + 40 * k, meta);
        c.drawText("Voltar fecha", left, panel.bottom - 26 * k, meta);
    }

    private void pickOption() {
        if (choiceTitle == null || choiceFocus >= choiceTitle.options.size()) return;
        Catalog.Title t = choiceTitle;
        String[] o = t.options.get(choiceFocus);
        if (!o[0].equals(t.app)) t.link = null;      // the page address belongs to the app it was looked up for
        t.app = o[0];
        t.pkg = o[1];
        choosing = false;
        host.redraw();
        launch(t);
    }

    private void launch(Catalog.Title t) {
        catalog.resolve(t, new Catalog.Resolved() {
            @Override public void done(final Catalog.Title title, boolean ok) {
                if (ok) {       // the title's own page when it is known, else the app
                    catalog.link(title, new Runnable() {
                        @Override public void run() {
                            if (!host.open(title.pkg, title.link, Recs.nameOf(title.app))) host.toast("Não consegui abrir " + Recs.nameOf(title.app) + ".");
                        }
                    });
                    return;
                }
                if (title.where.startsWith("Alugar")) host.toast("“" + title.name + "” só para alugar ou comprar (" + title.where.substring(title.where.indexOf(':') + 2) + ").");
                else if (title.whereKnown && !title.where.startsWith("Sem")) host.toast("“" + title.name + "” está em " + title.where + ", que não está na sua TV.");
                else if (catalog.inCinemas(title)) host.toast("“" + title.name + "” está em cartaz nos cinemas e ainda não está no streaming.");
                else host.toast("“" + title.name + "” não está em nenhum streaming por assinatura.");
            }
        });
    }

    // MARK: - Drawing

    private static int mix(int a, int b, float f) {
        int ar = (a >> 16) & 255, ag = (a >> 8) & 255, ab = a & 255, aa = a >>> 24;
        int br = (b >> 16) & 255, bg = (b >> 8) & 255, bb = b & 255, ba = b >>> 24;
        return (Math.round(aa + (ba - aa) * f) << 24) | (Math.round(ar + (br - ar) * f) << 16)
                | (Math.round(ag + (bg - ag) * f) << 8) | Math.round(ab + (bb - ab) * f);
    }

    private void paints(float k) {
        if (label != null && paintsFor == k) return;
        paintsFor = k;
        label = Ui.text(Ui.semibold, 32 * k, INK);
        name = Ui.text(Ui.semibold, 27 * k, INK);
        meta = Ui.text(Ui.medium, 23 * k, DIM);
        note = Ui.text(Ui.medium, 30 * k, DIM);
    }

    void draw(Canvas c, float k, float night, RectF area, boolean active) {
        paints(k);
        viewH = area.height() / k;
        this.active = active;
        if (searching && !active) {      // the focus left (Home out of an app, say): the search window closes with it
            choosing = false;
            back();
        }
        int ink = mix(INK, WHITE, night), dim = mix(DIM, 0xFF98989D, night);
        if (shelves.isEmpty()) {
            note.setColor(dim);
            c.drawText(Recs.hasKey(context) ? "Carregando títulos…" : "Configure a chave do TMDB para ver os títulos.",
                    area.left + 8 * k, area.top + 70 * k, note);
            return;
        }
        // The shelves are drawn on a layer of their own, so the bottom edge can fade out: what is cut off by the apps below
        // shows as "there is more" and not as an abrupt break
        int layer = c.saveLayer(area.left - EDGE * k, area.top - EDGE * k, area.right + EDGE * k, area.bottom + EDGE * k, null);
        c.clipRect(area.left - EDGE * k, area.top - EDGE * k, area.right + EDGE * k, area.bottom + EDGE * k);
        if (head() > 0) drawSearchRow(c, k, area.left, area.top - scroll.value * k, ink, dim, night);
        for (int i = 0; i < shelves.size(); i++) {
            float y = area.top + (head() + i * ROW_H - scroll.value) * k;
            if (y + ROW_H * k < area.top - EDGE * k || y > area.bottom + EDGE * k) continue;
            drawShelf(c, k, i, area.left, y, ink, dim, night);
        }
        float fadeH = 90 * k;
        if (fadeShader == null || fadeAt != area.bottom) {
            fadeAt = area.bottom;
            fadeShader = new LinearGradient(0, area.bottom - fadeH, 0, area.bottom, 0x00000000, 0xFF000000, Shader.TileMode.CLAMP);
            fade.setShader(fadeShader);
            fade.setXfermode(new PorterDuffXfermode(PorterDuff.Mode.DST_OUT));
        }
        c.drawRect(area.left - EDGE * k, area.bottom - fadeH, area.right + EDGE * k, area.bottom + EDGE * k, fade);
        if (scroll.value > 40) {      // scrolled: what is cut at the top fades out as well
            if (fadeTopShader == null || fadeTopAt != area.top) {
                fadeTopAt = area.top;
                // Only the strip above the focused shelf fades: its heading sits right at the top and must stay sharp
                fadeTopShader = new LinearGradient(0, area.top - EDGE * k, 0, area.top + 6 * k, 0xFF000000, 0x00000000, Shader.TileMode.CLAMP);
                fadeTop.setShader(fadeTopShader);
                fadeTop.setXfermode(new PorterDuffXfermode(PorterDuff.Mode.DST_OUT));
            }
            c.drawRect(area.left - EDGE * k, area.top - EDGE * k, area.right + EDGE * k, area.top + 6 * k, fadeTop);
        }
        c.restoreToCount(layer);
        if (searching) drawSearch(c, k, night, area, ink, dim);
        if (choosing) drawChoice(c, k, night, area, ink, dim);
        if (stageShow != null) {
            if (active) drawStage(c, k, night, area, ink, dim);
            else stageShow = null;      // the focus left (Home, another tab): the window closes with it
        }
    }

    /** "Onde assistir": the TV's apps that have the title, one per row, over the search window. */
    private void drawChoice(Canvas c, float k, float night, RectF area, int ink, int dim) {
        Catalog.Title t = choiceTitle;
        float rowH = 76 * k, w = 760 * k, h = (150 + t.options.size() * 76 + 70) * k;
        h = Math.min(h, area.height());
        RectF panel = new RectF(area.centerX() - w / 2, area.centerY() - h / 2, area.centerX() + w / 2, area.centerY() + h / 2);
        fill.setColor(0x99000000);
        c.drawRect(area.left - EDGE * k, area.top - EDGE * k, area.right + EDGE * k, area.bottom + EDGE * k, fill);
        fill.setColor(mix(0xFFF2F2F7, 0xFF2C2C2E, night));
        c.drawRoundRect(panel, 26 * k, 26 * k, fill);
        label.setColor(ink);
        c.drawText("Onde assistir", panel.left + 36 * k, panel.top + 58 * k, label);
        meta.setColor(dim);
        c.drawText(ellipsize(t.name, meta, w - 72 * k), panel.left + 36 * k, panel.top + 96 * k, meta);
        RectF cell = new RectF();
        float y = panel.top + 118 * k;
        for (int i = 0; i < t.options.size(); i++) {
            boolean on = i == choiceFocus;
            cell.set(panel.left + 28 * k, y + i * rowH, panel.right - 28 * k, y + (i + 1) * rowH - 8 * k);
            fill.setColor(on ? 0xFF0A84FF : mix(0xFFFFFFFF, 0xFF3A3A3C, night));
            c.drawRoundRect(cell, 14 * k, 14 * k, fill);
            name.setColor(on ? 0xFFFFFFFF : ink);
            c.drawText(ellipsize(t.options.get(i)[2], name, cell.width() - 48 * k), cell.left + 24 * k, cell.centerY() + Ui.halfCap(name), name);
        }
        meta.setColor(dim);
        c.drawText("↑ ↓ escolhe · OK abre · Voltar cancela", panel.left + 36 * k, panel.bottom - 22 * k, meta);
    }

    /** A magnifying glass centered at (cx, cy), `r` across the ring. */
    private void lens(Canvas c, float k, float cx, float cy, int color) {
        fill.setStyle(Paint.Style.STROKE);
        fill.setStrokeCap(Paint.Cap.ROUND);
        fill.setStrokeWidth(3.6f * k);
        fill.setColor(color);
        c.drawCircle(cx - 3 * k, cy - 3 * k, 10 * k, fill);
        c.drawLine(cx + 4.5f * k, cy + 4.5f * k, cx + 12 * k, cy + 12 * k, fill);
        fill.setStyle(Paint.Style.FILL);
        fill.setStrokeCap(Paint.Cap.BUTT);
    }

    /** The full-width "Buscar" row between the tabs and the shelves: a card with the lens and what OK does. */
    private void drawSearchRow(Canvas c, float k, float x, float y, int ink, int dim, float night) {
        boolean focused = active && onButton;
        box.set(x, y, x + SEARCH_W * k, y + SEARCH_ROW * k);
        fill.setColor(focused ? 0xFF0A84FF : mix(0xFFE5E5EA, 0xFF2C2C2E, night));
        c.drawRoundRect(box, 18 * k, 18 * k, fill);
        int fg = focused ? 0xFFFFFFFF : ink;
        lens(c, k, x + 44 * k, box.centerY() - 1 * k, fg);
        label.setColor(fg);
        c.drawText("Buscar filme ou série", x + 84 * k, box.centerY() + Ui.halfCap(label), label);
        if (focused) {
            meta.setColor(0xDDFFFFFF);
            String hint = "OK abre o teclado";
            c.drawText(hint, x + (SEARCH_W - 28) * k - meta.measureText(hint), box.centerY() + Ui.halfCap(meta), meta);
        }
    }

    /** "Buscar": the name being typed and a keyboard on the left, the titles found (with where each streams) on the right. */
    private void drawSearch(Canvas c, float k, float night, RectF area, int ink, int dim) {
        float w = 1700 * k, h = area.height() + 8 * k;
        RectF panel = new RectF(area.centerX() - w / 2, area.top - 6 * k, area.centerX() + w / 2, area.top - 6 * k + h);
        fill.setColor(0x99000000);
        c.drawRect(area.left - EDGE * k, area.top - EDGE * k, area.right + EDGE * k, area.bottom + EDGE * k, fill);
        fill.setColor(mix(0xFFF2F2F7, 0xFF2C2C2E, night));
        c.drawRoundRect(panel, 26 * k, 26 * k, fill);
        fill.setStyle(Paint.Style.STROKE);
        fill.setStrokeWidth(3 * k);
        fill.setColor(mix(0x40000000, 0x80FFFFFF, night));
        c.drawRoundRect(panel, 26 * k, 26 * k, fill);
        fill.setStyle(Paint.Style.FILL);
        float left = panel.left + 40 * k, keyW = 70 * k, keyH = 58 * k, gap = 6 * k, boxW = COLS * (keyW + gap) - gap;
        RectF cell = new RectF(left, panel.top + 26 * k, left + boxW, panel.top + 96 * k);
        fill.setColor(mix(0xFFFFFFFF, 0xFF1C1C1E, night));
        c.drawRoundRect(cell, 16 * k, 16 * k, fill);
        label.setColor(query.isEmpty() ? dim : ink);
        String shown = query.isEmpty() ? "Digite um filme ou série" : query + (inResults ? "" : "▏");
        c.drawText(ellipsize(shown, label, boxW - 40 * k), left + 20 * k, cell.centerY() + Ui.halfCap(label), label);
        float top = panel.top + 112 * k;
        for (int i = 0; i < K_COUNT; i++) {
            float kx, ky, kw = keyW;
            if (i < LETTERS) {
                kx = left + (i % COLS) * (keyW + gap);
                ky = top + (i / COLS) * (keyH + gap);
            } else {
                kw = (boxW - 2 * gap) / 3;
                kx = left + (i - LETTERS) * (kw + gap);
                ky = top + KEY_ROWS * (keyH + gap);
            }
            boolean on = !inResults && i == keyFocus;
            cell.set(kx, ky, kx + kw, ky + keyH);
            fill.setColor(on ? 0xFF0A84FF : mix(0xFFE0E0E6, 0xFF48484A, night));
            c.drawRoundRect(cell, 12 * k, 12 * k, fill);
            Paint p = i < LETTERS ? name : meta;
            p.setColor(on ? 0xFFFFFFFF : ink);
            String text = keyLabel(i);
            c.drawText(text, cell.centerX() - p.measureText(text) / 2, cell.centerY() + Ui.halfCap(p), p);
        }
        // The titles
        float rx = left + boxW + 44 * k, rw = panel.right - 40 * k - rx;
        int visible = Math.max(1, (int) ((panel.height() - 120 * k) / (RESULT_ROW_H * k)));
        if (resultFocus < resultTop) resultTop = resultFocus;
        if (resultFocus >= resultTop + visible) resultTop = resultFocus - visible + 1;
        resultTop = Math.max(0, Math.min(resultTop, Math.max(0, found.size() - visible)));
        meta.setColor(dim);
        String count = query.trim().isEmpty() ? "Os resultados aparecem aqui" : found.isEmpty() ? (looking ? "Procurando…" : "Nenhum título encontrado")
                : found.size() + (found.size() == 1 ? " título" : " títulos");
        c.drawText(count, rx, panel.top + 58 * k, meta);
        float listTop = panel.top + 78 * k, rowH = RESULT_ROW_H * k;
        for (int i = resultTop; i < Math.min(found.size(), resultTop + visible); i++) {
            Catalog.Title t = found.get(i);
            float y = listTop + (i - resultTop) * rowH;
            boolean on = inResults && i == resultFocus;
            cell.set(rx, y + 2 * k, rx + rw, y + rowH - 4 * k);
            fill.setColor(on ? 0xFF0A84FF : mix(0xFFFFFFFF, 0xFF3A3A3C, night));
            c.drawRoundRect(cell, 14 * k, 14 * k, fill);
            float tw = 150 * k, th = 84 * k, tx = rx + 12 * k, ty = y + (rowH - th) / 2 - 1 * k;
            box.set(tx, ty, tx + tw, ty + th);
            Bitmap b = Crests.get(context, t.posterUrl(), 500);
            if (b != null) {
                c.save();
                clip.reset();
                clip.addRoundRect(box, 8 * k, 8 * k, Path.Direction.CW);
                c.clipPath(clip);
                // The picture fills the box without stretching: the sides (or the bottom, for a tall one) are cropped
                float scale = Math.max(tw / b.getWidth(), th / b.getHeight());
                float vw = tw / scale, vh = th / scale;
                int sl = Math.round((b.getWidth() - vw) / 2), st = Math.round((b.getHeight() - vh) * (t.tallPicture ? 0.25f : 0.5f));
                crop.set(sl, st, Math.round(sl + vw), Math.round(st + vh));
                c.drawBitmap(b, crop, box, image);
                c.restore();
            } else {
                fill.setColor(mix(0xFFDADADF, 0xFF2C2C2E, night));
                c.drawRoundRect(box, 8 * k, 8 * k, fill);
            }
            float textX = tx + tw + 20 * k, textW = rx + rw - textX - 16 * k;
            name.setColor(on ? 0xFFFFFFFF : ink);
            c.drawText(ellipsize(t.name, name, textW), textX, y + 34 * k, name);
            StringBuilder m = new StringBuilder(t.kind.equals("tv") ? "Série" : "Filme");
            if (!t.year.isEmpty()) m.append("  ·  ").append(t.year);
            if (t.rating > 0) m.append("  ·  ★ ").append(String.format(java.util.Locale.US, "%.1f", t.rating));
            meta.setColor(on ? 0xDDFFFFFF : dim);
            c.drawText(ellipsize(m.toString(), meta, textW), textX, y + 62 * k, meta);
            if (t.whereKnown && !t.providers.isEmpty()) {
                drawChips(c, k, t, textX, y + 70 * k, textW, on, night, dim);
                continue;
            }
            String where = t.whereKnown ? t.where : "…";
            if (catalog.inCinemas(t)) where = "Nos cinemas · " + where;
            meta.setColor(on ? 0xFFFFFFFF : t.pkg != null ? 0xFF248A3D : dim);
            c.drawText(ellipsize((t.pkg != null ? "▶ " : "") + where, meta, textW), textX, y + 90 * k, meta);
        }
        meta.setColor(dim);
        String hint = inResults ? "↑ ↓ títulos · OK abre no app · ← teclado · Voltar fecha" : "↑ ↓ ← → letras · OK digita · → resultados · Voltar fecha";
        c.drawText(hint, panel.left + 40 * k, panel.bottom - 20 * k, meta);
    }

    /** "Onde assistir" on a result's line: a chip per service. Green: an app on this TV; outlined: not on the TV; "alugar"/"comprar" after the name when it isn't a subscription. */
    private void drawChips(Canvas c, float k, Catalog.Title t, float x, float top, float width, boolean on, float night, int dim) {
        float size = meta.getTextSize();
        meta.setTextSize(20 * k);
        float h = 26 * k, gap = 8 * k, pad = 12 * k, at = x;
        RectF chip = new RectF();
        List<String[]> list = t.providers;
        boolean cinema = catalog.inCinemas(t);
        for (int i = cinema ? -1 : 0; i < list.size(); i++) {
            String[] p = i < 0 ? null : list.get(i);
            String text = p == null ? "Nos cinemas" : p[0] + (p[1].equals("rent") ? " · alugar" : p[1].equals("buy") ? " · comprar" : "");
            float w = meta.measureText(text) + 2 * pad;
            if (at + w > x + width) {
                String more = "+" + (list.size() - Math.max(i, 0));
                meta.setColor(on ? 0xFFFFFFFF : dim);
                c.drawText(more, at, top + h / 2 + Ui.halfCap(meta), meta);
                break;
            }
            chip.set(at, top, at + w, top + h);
            boolean mine = p != null && p[2].equals("1");
            if (p == null) {
                fill.setColor(on ? 0x66FFFFFF : 0xE6E5322D);
                c.drawRoundRect(chip, h / 2, h / 2, fill);
                meta.setColor(0xFFFFFFFF);
            } else if (mine) {
                fill.setColor(on ? 0x66FFFFFF : mix(0x33248A3D, 0x66248A3D, night));
                c.drawRoundRect(chip, h / 2, h / 2, fill);
                meta.setColor(on ? 0xFFFFFFFF : mix(0xFF1D7A33, 0xFF5BD27A, night));
            } else {
                fill.setStyle(Paint.Style.STROKE);
                fill.setStrokeWidth(2 * k);
                fill.setColor(on ? 0x99FFFFFF : mix(0x55000000, 0x66FFFFFF, night));
                c.drawRoundRect(chip, h / 2, h / 2, fill);
                fill.setStyle(Paint.Style.FILL);
                meta.setColor(on ? 0xDDFFFFFF : dim);
            }
            c.drawText(text, at + pad, chip.centerY() + Ui.halfCap(meta), meta);
            at += w + gap;
        }
        meta.setTextSize(size);
    }

    private void drawShelf(Canvas c, float k, int i, float x, float y, int ink, int dim, float night) {
        Catalog.Shelf shelf = shelves.get(i);
        label.setColor(active && i == row ? ink : dim);       // the focused shelf's heading stands out, the others step back
        c.drawText(shelf.title, x + 8 * k, y + 36 * k, label);
        float shift = sideways.get(i).value, pitch = POSTER_W + GAP;
        float top = y + LABEL_H * k;
        for (int j = 0; j < shelf.items.size(); j++) {
            float left = j * pitch - shift;
            if (left + POSTER_W < -EDGE || left > WIDTH + EDGE) continue;
            boolean focused = active && i == row && j == columns.get(i);
            drawTitle(c, k, shelf.items.get(j), x + left * k, top, focused, ink, dim, night);
        }
    }

    private void drawTitle(Canvas c, float k, Catalog.Title t, float x, float y, boolean focused, int ink, int dim, float night) {
        float w = POSTER_W * k, h = POSTER_H * k, r = 14 * k;
        float grow = focused ? 1.07f : 1f;
        float cx = x + w / 2, cy = y + h / 2 - (focused ? 6 * k : 0);
        box.set(cx - w * grow / 2, cy - h * grow / 2, cx + w * grow / 2, cy + h * grow / 2);
        if (focused) {
            fill.setColor(0x38000000);
            box.offset(0, 10 * k);
            c.drawRoundRect(box, r, r, fill);
            box.offset(0, -10 * k);
        }
        Bitmap b = Crests.get(context, t.posterUrl(), 360);
        if (b != null) {
            c.save();
            clip.reset();
            clip.addRoundRect(box, r, r, Path.Direction.CW);
            c.clipPath(clip);
            if (t.stage()) {        // the theater's pictures aren't quite 16:9: cropped at the sides, never stretched
                cover(b, box.width(), box.height(), 0.5f);
                c.drawBitmap(b, crop, box, image);
            } else {
                c.drawBitmap(b, null, box, image);
            }
            c.restore();
        } else {
            fill.setColor(mix(0xFFDADADF, 0xFF2C2C2E, night));
            c.drawRoundRect(box, r, r, fill);
        }
        if (focused) {
            rim.setColor(0xF2FFFFFF);
            rim.setStrokeWidth(4 * k);
            c.drawRoundRect(box, r, r, rim);
        }
        if (catalog.inCinemas(t)) {      // a movie in the cinemas now: a red tag on the poster's corner
            meta.setColor(0xFFFFFFFF);
            String tag = "NOS CINEMAS";
            float pw = meta.measureText(tag) + 24 * k, ph = 38 * k, px = box.left + 12 * k, py = box.top + 12 * k;
            RectF pill = new RectF(px, py, px + pw, py + ph);
            fill.setColor(0xE6E5322D);
            c.drawRoundRect(pill, ph / 2, ph / 2, fill);
            c.drawText(tag, px + 12 * k, pill.centerY() + Ui.halfCap(meta), meta);
        }
        float tx = x + 2 * k, base = y + h + 40 * k, width = w;
        name.setColor(ink);
        List<String> lines = wrap(t.display(), name, width, 3);
        for (int i = 0; i < lines.size(); i++) c.drawText(lines.get(i), tx, base + 32 * i * k, name);
        meta.setColor(dim);
        if (t.stage()) {        // the dates and the kind of show ("5/12 a 20/12  ·  Show")
            String when = t.where.isEmpty() ? t.year : t.year + "  ·  " + t.where;
            c.drawText(ellipsize(when, meta, width), tx, base + (32 * (lines.size() - 1) + 36) * k, meta);
            return;
        }
        StringBuilder m = new StringBuilder();
        if (t.rating > 0) m.append("★ ").append(String.format(java.util.Locale.US, "%.1f", t.rating));
        if (!t.year.isEmpty()) m.append(m.length() > 0 ? "  ·  " : "").append(t.year);
        if (t.app == null && !t.asked && !t.resolved && Recs.hasKey(context)) {     // a poster on screen asks once which of the TV's apps has it
            t.asked = true;
            catalog.where(t, new Runnable() { @Override public void run() { host.redraw(); } });
        }
        if (t.app != null) m.append(m.length() > 0 ? "  ·  " : "").append(Recs.nameOf(t.app));
        c.drawText(ellipsize(m.toString(), meta, width), tx, base + (32 * (lines.size() - 1) + 36) * k, meta);
    }

    /** Up to `max` lines, each broken at a space; the last one ends with "…" only when the title still doesn't fit. */
    private List<String> wrap(String s, Paint p, float width, int max) {
        fit.set(p);
        List<String> out = new ArrayList<>();
        String rest = s.trim();
        while (!rest.isEmpty() && out.size() < max) {
            if (out.size() == max - 1 || fit.measureText(rest) <= width) {
                out.add(TextUtils.ellipsize(rest, fit, width, TextUtils.TruncateAt.END).toString());
                break;
            }
            int cut = -1;
            for (int i = 1; i < rest.length(); i++) {
                if (fit.measureText(rest, 0, i) > width) break;
                if (rest.charAt(i) == ' ') cut = i;
            }
            if (cut < 0) {
                cut = TextUtils.ellipsize(rest, fit, width, TextUtils.TruncateAt.END).length();
                if (cut <= 1) cut = Math.min(rest.length(), 8);
            }
            out.add(rest.substring(0, cut).trim());
            rest = rest.substring(cut).trim();
        }
        return out;
    }

    private String ellipsize(String s, Paint p, float width) {
        fit.set(p);
        return TextUtils.ellipsize(s, fit, width, TextUtils.TruncateAt.END).toString();
    }
}
