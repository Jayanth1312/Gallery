package dev.bloodnative.tour;

import android.Manifest.permission;
import android.app.Activity;
import android.content.*;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.graphics.*;
import android.net.Uri;
import android.os.Build;
import android.provider.MediaStore;
import android.provider.MediaStore.MediaColumns;
import android.provider.Settings;
import android.view.*;
import android.widget.*;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.*;

// Thin native Android media grid for the Hybrid architecture:
// - Permissions, MediaStore cursor queries (no JSON bulk transfer), recycled ListView tiles,
//   Previews.prefetch() thumbnail caching, scroll position save/restore, and ViewerActivity launch.
// - All chrome UI (shade, header, borders, menus, bottom bar, icons), navigation, filter state,
//   theme palette, and back stack live in Blood (gallery/src/).
final class GalleryGrid extends ListView {
    static final int ACCESS = 8251;
    private static final int COLUMNS = 5, FOLDER_COLUMNS = 3;

    interface StateListener {
        void onState(String kind, int page, String folder, int count, boolean loading);
    }

    private final Activity activity;
    private final ContentResolver resolver;
    private final ExecutorService scanner = Executors.newSingleThreadExecutor();
    private final Previews previews;
    private volatile int generation;
    private List<Row> rows = Collections.emptyList();
    private final Timeline adapter = new Timeline();
    private volatile boolean allowRetry;
    StateListener listener;

    private int page;
    private String folder = "";
    private boolean oldest;
    private boolean includePhotos = true, includeVideos = true;
    private boolean onlyFavourites, onlyCaptures, hideCustomised;
    private boolean resetPosition;
    private boolean initialized;
    private int lastResetSeq = -1, lastTopSeq = -1;
    private final Row footer = new Row("", false);
    private boolean dark;
    private boolean restored;
    private int headerHeight, footerHeight = 192;
    private final Row spacer = new Row("", false);
    private int previousFirst = -1, previousCount;

    GalleryGrid(Activity activity) {
        super(activity);
        this.activity = activity;
        resolver = activity.getContentResolver();
        previews = new Previews(activity);
        page = activity.getPreferences(0).getInt("page", 0);
        applyTheme(isSystemDark());
        setDivider(null);
        setSelector(android.R.color.transparent);
        setAdapter(adapter);
        setOnScrollListener(new OnScrollListener() {
            public void onScrollStateChanged(AbsListView list, int state) {
                if (state == SCROLL_STATE_IDLE) savePosition();
            }
            public void onScroll(AbsListView list, int first, int count, int total) {
                if (count == 0 || total != rows.size()) return;
                if (first == previousFirst && count == previousCount) return;
                previousCount = count;
                boolean forward = first >= previousFirst;
                previousFirst = first;
                previews.prefetch(rows, first, count, forward);
            }
        });
        for (UriPermission grant : resolver.getPersistedUriPermissions()) {
            if (grant.isReadPermission() && android.provider.DocumentsContract.isTreeUri(grant.getUri())) {
                try { resolver.releasePersistableUriPermission(grant.getUri(), Intent.FLAG_GRANT_READ_URI_PERMISSION); }
                catch (SecurityException ignored) {}
            }
        }
    }

    private boolean isSystemDark() {
        return (getResources().getConfiguration().uiMode & android.content.res.Configuration.UI_MODE_NIGHT_MASK)
            == android.content.res.Configuration.UI_MODE_NIGHT_YES;
    }

    private boolean inFolder() { return !folder.isEmpty(); }

    private void emit(String kind, int nextPage, String nextFolder, int count, boolean loading) {
        final StateListener target = listener;
        if (target == null) return;
        post(() -> target.onState(kind, nextPage, nextFolder, count, loading));
    }

    void notifyInitialState() {
        if (page != 0) emit("restore_page", page, "", 0, true);
    }

    void sync(int nextPage, String nextFolder, boolean nextOldest,
              boolean photos, boolean videos, boolean favourites, boolean captures, boolean standard,
              int nextHeaderHeight, int nextFooterHeight, boolean nextDark,
              int resetSeq, int topSeq) {
        String normalizedFolder = nextFolder == null ? "" : nextFolder;
        boolean navChanged = initialized && (page != nextPage || !folder.equals(normalizedFolder));
        boolean queryChanged = !initialized || navChanged || oldest != nextOldest
            || includePhotos != photos || includeVideos != videos
            || onlyFavourites != favourites || onlyCaptures != captures || hideCustomised != standard;
        boolean layoutChanged = headerHeight != nextHeaderHeight || footerHeight != nextFooterHeight;
        boolean themeChanged = dark != nextDark;
        boolean shouldReset = lastResetSeq >= 0 && resetSeq != lastResetSeq;
        boolean shouldScrollTop = lastTopSeq >= 0 && topSeq != lastTopSeq;

        lastResetSeq = resetSeq;
        lastTopSeq = topSeq;
        if (navChanged) {
            savePosition();
            restored = false;
            activity.getPreferences(0).edit().putInt("page", nextPage).remove("folder").apply();
        }
        initialized = true;
        page = nextPage;
        folder = normalizedFolder;
        oldest = nextOldest;
        includePhotos = photos;
        includeVideos = videos;
        onlyFavourites = favourites;
        onlyCaptures = captures;
        hideCustomised = standard;
        headerHeight = Math.max(0, nextHeaderHeight);
        footerHeight = Math.max(0, nextFooterHeight);

        if (themeChanged) applyTheme(nextDark);
        else if (layoutChanged) post(adapter::notifyDataSetChanged);

        if (shouldReset) {
            resetPosition = true;
            restored = false;
        }
        if (queryChanged) {
            if (navChanged) {
                show(Collections.singletonList(new Row("Loading\u2026", true)));
                setSelection(0);
            }
            refresh();
        } else if (shouldScrollTop) {
            smoothScrollToPosition(0);
        }
    }

    void applyTheme() {
        applyTheme(isSystemDark());
    }

    @SuppressWarnings("deprecation")
    private void applyTheme(boolean night) {
        dark = night;
        activity.getWindow().setStatusBarColor(Color.TRANSPARENT);
        activity.getWindow().setNavigationBarColor(dark ? Color.BLACK : 0xfff5f6f8);
        View decor = activity.getWindow().getDecorView();
        int flags = SYSTEM_UI_FLAG_LIGHT_STATUS_BAR | SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
        int current = decor.getSystemUiVisibility();
        decor.setSystemUiVisibility(dark ? current & ~flags : current | flags);
        if (getAdapter() != null) adapter.notifyDataSetChanged();
    }

    private String pref(String key) {
        if (page == 0) {
            int mask = filterKey();
            return mask == 0 && !oldest ? key : "photos/" + mask + "/" + oldest + "/" + key;
        }
        return page + "//" + key;
    }

    private int filterKey() {
        int key = 0;
        if (!includeVideos) key |= 1;
        if (!includePhotos) key |= 2;
        if (onlyCaptures) key |= 4;
        if (onlyFavourites) key |= 8;
        if (hideCustomised) key |= 16;
        return key;
    }

    void savePosition() {
        if (inFolder() || !restored || getChildCount() == 0 || rows.isEmpty()) return;
        int index = getFirstVisiblePosition();
        if (index >= rows.size() || rows.get(index).message) return;
        if (index == 0) {
            activity.getPreferences(0).edit().remove(pref("anchor")).putInt(pref("row"), 0)
                .putInt(pref("offset"), getChildAt(0).getTop()).apply();
            return;
        }
        boolean date = rows.get(index).items.isEmpty();
        int media = date ? index + 1 : index;
        if (media >= rows.size() || rows.get(media).items.isEmpty()) return;
        activity.getPreferences(0).edit()
            .putString(pref("anchor"), rows.get(media).items.get(0).uri.toString())
            .putBoolean(pref("day"), date).putInt(pref("row"), index)
            .putInt(pref("offset"), getChildAt(0).getTop()).apply();
    }

    static int locate(List<Row> rows, String anchor, boolean day, int fallback) {
        for (int i = 0; i < rows.size(); i++) {
            for (Item item : rows.get(i).items) {
                if (anchor.equals(String.valueOf(item.uri))) {
                    return day && i > 0 && rows.get(i - 1).items.isEmpty() ? i - 1 : i;
                }
            }
        }
        return Math.min(fallback, Math.max(0, rows.size() - 1));
    }

    @Override protected void onLayout(boolean changed, int l, int t, int r, int b) {
        super.onLayout(changed, l, t, r, b);
        if (!restored && headerHeight > 0 && rows.size() >= 4) post(this::restorePosition);
    }

    private void restorePosition() {
        if (restored || rows.size() < 4 || headerHeight == 0 || getWidth() == 0) return;
        restored = true;
        if (inFolder()) {
            setSelectionFromTop(0, 0);
            return;
        }
        SharedPreferences state = activity.getPreferences(0);
        String anchor = state.getString(pref("anchor"), null);
        int index = anchor == null ? 0 : locate(rows, anchor, state.getBoolean(pref("day"), false), state.getInt(pref("row"), 0));
        int offset = state.getInt(pref("offset"), 0);
        if (index == 0 && offset == 0 && getFirstVisiblePosition() == 0 && getChildCount() > 0 && getChildAt(0).getTop() == 0) return;
        setSelectionFromTop(index, offset);
        postOnAnimation(() -> {
            if (getChildCount() > 0 && getFirstVisiblePosition() != index)
                setSelectionFromTop(index, offset);
        });
    }

    @Override protected void dispatchDraw(Canvas canvas) {
        int save = canvas.save();
        canvas.clipRect(0, 0, getWidth(), getHeight());
        super.dispatchDraw(canvas);
        canvas.restoreToCount(save);
    }

    private boolean granted(String name) {
        return activity.checkSelfPermission(name) == PackageManager.PERMISSION_GRANTED;
    }

    private void ask() {
        String[] permissions = Build.VERSION.SDK_INT >= 34 ?
            new String[]{permission.READ_MEDIA_IMAGES, permission.READ_MEDIA_VIDEO, permission.READ_MEDIA_VISUAL_USER_SELECTED} :
            Build.VERSION.SDK_INT >= 33 ? new String[]{permission.READ_MEDIA_IMAGES, permission.READ_MEDIA_VIDEO} :
            new String[]{permission.READ_EXTERNAL_STORAGE};
        activity.getPreferences(0).edit().putBoolean("asked", true).apply();
        activity.requestPermissions(permissions, ACCESS);
    }

    private void accessOptions() {
        String name = Build.VERSION.SDK_INT >= 33 ? permission.READ_MEDIA_IMAGES : permission.READ_EXTERNAL_STORAGE;
        if (activity.shouldShowRequestPermissionRationale(name) ||
            (Build.VERSION.SDK_INT >= 34 && granted(permission.READ_MEDIA_VISUAL_USER_SELECTED))) ask();
        else activity.startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            Uri.parse("package:" + activity.getPackageName())));
    }

    static final class Item {
        final Uri uri;
        final long time;
        final boolean video;
        final String key, duration, directory;
        final long bytes;
        final boolean cover;
        Item(Uri uri, long time, boolean video, long modified, long millis) {
            this(uri, time, video, modified, millis, "", 0, false);
        }
        Item(Uri uri, long time, boolean video, long modified, long millis, String directory, long bytes, boolean cover) {
            this.directory = directory;
            this.bytes = bytes;
            this.cover = cover;
            this.uri = uri;
            this.time = time;
            this.video = video;
            key = uri + "/" + modified + (cover ? "/cover" : "");
            duration = video ? formatDuration(millis) : "";
        }
    }

    static String formatDuration(long millis) {
        long seconds = Math.max(0, millis / 1000);
        return seconds >= 3600 ? String.format(Locale.ROOT, "%d:%02d:%02d", seconds / 3600, seconds / 60 % 60, seconds % 60)
            : String.format(Locale.ROOT, "%d:%02d", seconds / 60, seconds % 60);
    }

    static String folderName(String directory) {
        String path = directory.substring(directory.indexOf(':') + 1);
        if (path.endsWith("/")) path = path.substring(0, path.length() - 1);
        return path.isEmpty() ? "Storage" : path.substring(path.lastIndexOf('/') + 1);
    }

    static final class Folder {
        final String directory;
        Item latest;
        long bytes;
        int count;
        Folder(String path) { directory = path; }
        void add(Item item) {
            count++;
            bytes += item.bytes;
            if (latest == null || latest.time < item.time) latest = item;
        }
    }

    static List<Row> folders(List<Item> media) {
        Map<String, Folder> byPath = new LinkedHashMap<>();
        for (Item item : media) byPath.computeIfAbsent(item.directory, Folder::new).add(item);
        List<Folder> ordered = new ArrayList<>(byPath.values());
        ordered.sort(Comparator.comparingLong((Folder f) -> f.latest.time).reversed().thenComparing(f -> f.directory));
        List<Row> result = new ArrayList<>();
        Row row = null;
        for (Folder f : ordered) {
            if (row == null || row.items.size() == FOLDER_COLUMNS) {
                row = new Row(null, false);
                result.add(row);
            }
            row.folders.add(f);
            Item m = f.latest;
            row.items.add(new Item(m.uri, m.time, m.video, m.time, 0, f.directory, m.bytes, true));
        }
        return result;
    }

    static final class Row {
        final List<Folder> folders = new ArrayList<>(FOLDER_COLUMNS);
        final String text;
        final boolean message;
        final List<Item> items = new ArrayList<>(COLUMNS);
        Row(String text, boolean message) { this.text = text; this.message = message; }
    }

    static List<Row> group(List<Item> media, ZoneId zone, int year, boolean ascending) {
        Comparator<Item> order = Comparator.comparingLong(m -> m.time);
        if (!ascending) order = order.reversed();
        media.sort(Comparator.comparing((Item m) -> m.time <= 0).thenComparing(order)
            .thenComparing(m -> String.valueOf(m.uri)));
        List<Row> result = new ArrayList<>();
        DateTimeFormatter recent = DateTimeFormatter.ofPattern("d MMM");
        DateTimeFormatter older = DateTimeFormatter.ofPattern("d MMM yyyy");
        String previous = null;
        Row line = null;
        for (Item m : media) {
            LocalDate date = Instant.ofEpochMilli(m.time).atZone(zone).toLocalDate();
            String day = m.time <= 0 ? "Unknown date" : date.format(date.getYear() == year ? recent : older);
            if (!day.equals(previous)) {
                result.add(new Row(day, false));
                previous = day;
                line = null;
            }
            if (line == null || line.items.size() == COLUMNS) {
                line = new Row(null, false);
                result.add(line);
            }
            line.items.add(m);
        }
        return result;
    }

    private static boolean matchesPath(String directory, String name, boolean captures, boolean standard) {
        if (!captures && !standard) return true;
        String path = directory.substring(directory.indexOf(':') + 1).toLowerCase(Locale.ROOT);
        String source = (path + "/" + (name == null ? "" : name.toLowerCase(Locale.ROOT)))
            .replace(" ", "").replace("_", "").replace("-", "");
        boolean capture = source.contains("screenshot") || source.contains("screenrecord")
            || source.contains("screencapture") || source.contains("screencast");
        if (captures && !capture) return false;
        return !standard || capture || path.startsWith("dcim/") || path.startsWith("download/")
            || path.startsWith("android/media/") || path.equals("pictures/") || path.equals("movies/")
            || path.startsWith("whatsapp/media/");
    }

    void refresh() {
        int run = ++generation;
        boolean legacy = Build.VERSION.SDK_INT < 33;
        boolean partial = Build.VERSION.SDK_INT >= 34 && granted(permission.READ_MEDIA_VISUAL_USER_SELECTED);
        boolean images = legacy ? granted(permission.READ_EXTERNAL_STORAGE) : granted(permission.READ_MEDIA_IMAGES);
        boolean videos = legacy ? images : granted(permission.READ_MEDIA_VIDEO);
        allowRetry = !(images && videos);
        if (!images && !videos && !partial) {
            previews.clear();
            show(Collections.singletonList(new Row("Allow access to see your photos and videos.\nTap here to manage access.", true)));
            if (!activity.getPreferences(0).getBoolean("asked", false)) ask();
            return;
        }
        if (rows.isEmpty()) show(Collections.singletonList(new Row("Loading photos\u2026", true)));
        final boolean trash = page == 2, cards = page == 1 && !inFolder();
        final String path = inFolder() ? folder : null;
        final boolean wantPhotos = includePhotos, wantVideos = includeVideos;
        final boolean favOnly = onlyFavourites, capOnly = onlyCaptures, stdOnly = hideCustomised;
        final boolean ascending = oldest;
        if (trash && Build.VERSION.SDK_INT < 30) {
            show(Collections.singletonList(new Row("Shared Bin requires Android 11 or later.", true)));
            return;
        }
        scanner.execute(() -> {
            ArrayList<Item> media = new ArrayList<>();
            boolean failed = false;
            try {
                if (wantPhotos && (images || partial)) read(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, false, media, run, trash, path, favOnly, capOnly, stdOnly);
                if (wantVideos && (videos || partial)) read(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, true, media, run, trash, path, favOnly, capOnly, stdOnly);
            } catch (RuntimeException error) { failed = true; }
            if (run != generation) return;
            List<Row> result = cards ? folders(media) : group(media, ZoneId.systemDefault(), LocalDate.now().getYear(), ascending);
            if (failed) result.add(0, new Row("Could not read all media. Tap to refresh.", true));
            else if (allowRetry) result.add(0, new Row("Limited access \u00b7 Manage photos and videos", true));
            boolean filtered = !wantPhotos || !wantVideos || favOnly || capOnly || stdOnly;
            if (!failed && media.isEmpty()) result.add(new Row(filtered ? "No matches. Change the filters or choose All." : trash ?
                "No items in Android\u2019s shared bin.\nPrivate bins in other apps may differ." : "No photos or videos yet", true));
            activity.runOnUiThread(() -> { if (run == generation && (resetPosition || !sameTimeline(result))) show(result); });
        });
    }

    private void read(Uri collection, boolean video, List<Item> items, int run, boolean trash, String path,
                      boolean favOnly, boolean capOnly, boolean stdOnly) {
        String[] columns = {MediaColumns._ID, MediaColumns.DATE_TAKEN, MediaColumns.DATE_MODIFIED,
                            MediaColumns.DATE_ADDED, MediaColumns.DURATION, MediaColumns.RELATIVE_PATH,
                            MediaColumns.VOLUME_NAME, MediaColumns.SIZE, MediaColumns.DISPLAY_NAME};
        android.os.Bundle query = new android.os.Bundle();
        String selection = MediaColumns.IS_PENDING + "=0";
        if (favOnly && Build.VERSION.SDK_INT >= 30) selection += " AND " + MediaColumns.IS_FAVORITE + "=1";
        query.putString(ContentResolver.QUERY_ARG_SQL_SELECTION, selection);
        if (Build.VERSION.SDK_INT >= 30) {
            query.putInt(MediaStore.QUERY_ARG_MATCH_TRASHED, trash ? MediaStore.MATCH_ONLY : MediaStore.MATCH_EXCLUDE);
            columns = Arrays.copyOf(columns, columns.length + 2);
            columns[9] = MediaColumns.IS_TRASHED;
            columns[10] = MediaColumns.IS_FAVORITE;
        }
        try (Cursor c = resolver.query(collection, columns, query, null)) {
            if (c == null) throw new IllegalStateException();
            while (run == generation && c.moveToNext()) {
                if (Build.VERSION.SDK_INT >= 30 && (c.getInt(9) != 0) != trash) continue;
                if (favOnly && (Build.VERSION.SDK_INT < 30 || c.getInt(10) == 0)) continue;
                String dir = c.getString(6) + ":" + (c.isNull(5) ? "" : c.getString(5));
                if (path != null && !path.equals(dir)) continue;
                if (!matchesPath(dir, c.getString(8), capOnly, stdOnly)) continue;
                long modified = c.getLong(2);
                long taken = c.getLong(1);
                long date = taken > 0 ? taken : Math.max(0, modified > 0 ? modified : c.getLong(3)) * 1000;
                items.add(new Item(ContentUris.withAppendedId(collection, c.getLong(0)), date, video, modified, c.getLong(4), dir, c.getLong(7), false));
            }
        }
    }

    private boolean sameTimeline(List<Row> result) {
        if (result.size() + 2 != rows.size()) return false;
        for (int i = 0; i < result.size(); i++) {
            Row a = rows.get(i + 1), b = result.get(i);
            if (!Objects.equals(a.text, b.text) || a.items.size() != b.items.size()) return false;
            for (int j = 0; j < a.items.size(); j++) {
                Item x = a.items.get(j), y = b.items.get(j);
                if (x.cover != y.cover) return false;
                if (x.cover && (a.folders.get(j).bytes != b.folders.get(j).bytes ||
                    a.folders.get(j).count != b.folders.get(j).count || !x.directory.equals(y.directory))) return false;
                if (!x.key.equals(y.key) || !x.duration.equals(y.duration)) return false;
            }
        }
        return true;
    }

    private void show(List<Row> result) {
        savePosition();
        previousFirst = -1;
        restored = false;
        rows = new ArrayList<>(result.size() + 2);
        rows.add(spacer);
        rows.addAll(result);
        rows.add(footer);
        int count = 0;
        for (Row row : result) count += row.items.size();
        boolean loading = result.size() == 1 && result.get(0).text != null && result.get(0).text.startsWith("Loading");
        emit("count", page, folder, count, loading);
        adapter.notifyDataSetChanged();
        if (resetPosition) {
            resetPosition = false;
            restored = true;
            setSelectionFromTop(0, 0);
        }
    }

    void close() {
        generation++;
        scanner.shutdownNow();
        previews.close();
    }

    private int dp(float size) { return Math.round(size * getResources().getDisplayMetrics().density); }

    private final class Timeline extends BaseAdapter {
        public int getCount() { return rows.size(); }
        public Row getItem(int i) { return rows.get(i); }
        public long getItemId(int i) { return i; }
        public int getViewTypeCount() { return 4; }
        public int getItemViewType(int i) { return i == 0 || i == rows.size() - 1 ? 2 : !getItem(i).folders.isEmpty() ? 3 : getItem(i).text == null ? 0 : 1; }

        public View getView(int i, View old, ViewGroup parent) {
            Row row = getItem(i);
            if (row == spacer || row == footer) {
                View space = old == null ? new View(activity) : old;
                space.setLayoutParams(new AbsListView.LayoutParams(-1, row == footer ? Math.max(1, footerHeight) : Math.max(1, headerHeight)));
                return space;
            }
            if (!row.folders.isEmpty()) {
                LinearLayout cards = (LinearLayout) old;
                if (cards == null) {
                    cards = new LinearLayout(activity);
                    cards.setPadding(dp(8), dp(6), dp(8), dp(10));
                    for (int j = 0; j < FOLDER_COLUMNS; j++) cards.addView(new Card(), new LinearLayout.LayoutParams(0, -2, 1));
                }
                for (int j = 0; j < FOLDER_COLUMNS; j++) {
                    Card card = (Card) cards.getChildAt(j);
                    if (j < row.items.size()) card.bind(row.folders.get(j), row.items.get(j));
                    else card.setVisibility(INVISIBLE);
                }
                return cards;
            }
            if (row.text != null) {
                TextView label = old == null ? new TextView(activity) : (TextView) old;
                label.setText(row.text);
                label.setTextSize(16);
                label.setGravity(row.message ? Gravity.CENTER : Gravity.START);
                label.setTextColor(dark ? (row.message ? 0xffbec3ca : 0xfff3f4f6)
                    : (row.message ? 0xff545b64 : 0xff17191b));
                label.setPadding(dp(16), dp(row.message ? 48 : 9), dp(16), dp(7));
                label.setLineSpacing(dp(4), 1);
                label.setOnClickListener(null);
                label.setClickable(false);
                if (row.message && row.text.contains("Tap to refresh")) label.setOnClickListener(v -> refresh());
                else if (row.message && allowRetry) label.setOnClickListener(v -> accessOptions());
                return label;
            }
            LinearLayout strip = (LinearLayout) old;
            if (strip == null) {
                strip = new LinearLayout(activity);
                for (int j = 0; j < COLUMNS; j++)
                    strip.addView(new Tile(), new LinearLayout.LayoutParams(0, -1, 1));
            }
            int size = Math.max(1, parent.getWidth() / COLUMNS);
            if (strip.getLayoutParams() == null || strip.getLayoutParams().height != size)
                strip.setLayoutParams(new AbsListView.LayoutParams(-1, size));
            for (int j = 0; j < COLUMNS; j++)
                ((Tile) strip.getChildAt(j)).bind(j < row.items.size() ? row.items.get(j) : null);
            return strip;
        }
    }

    private final class Card extends LinearLayout {
        final Tile cover = new Tile();
        final TextView name = new TextView(activity), info = new TextView(activity);
        Card() {
            super(activity);
            setOrientation(VERTICAL);
            setPadding(dp(4), 0, dp(4), 0);
            cover.setClickable(false);
            cover.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
            cover.setOutlineProvider(new ViewOutlineProvider() {
                public void getOutline(View v, Outline outline) {
                    outline.setRoundRect(0, 0, v.getWidth(), v.getHeight(), dp(11));
                }
            });
            cover.setClipToOutline(true);
            addView(cover, new LinearLayout.LayoutParams(-1, 1));
            for (TextView label : new TextView[]{name, info}) {
                label.setSingleLine();
                label.setEllipsize(android.text.TextUtils.TruncateAt.END);
                addView(label, new LinearLayout.LayoutParams(-1, -2));
            }
            name.setTextSize(14);
            name.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
            name.setPadding(0, dp(6), 0, 0);
            info.setTextSize(11);
        }
        void bind(Folder f, Item item) {
            setVisibility(VISIBLE);
            cover.bind(item);
            name.setText(folderName(f.directory));
            String size = android.text.format.Formatter.formatShortFileSize(activity, f.bytes);
            info.setText(f.count + " \u00b7 " + size);
            setContentDescription(name.getText() + ", " + f.count + (f.count == 1 ? " item, " : " items, ") + size);
            name.setTextColor(dark ? Color.WHITE : 0xff191c20);
            info.setTextColor(dark ? 0xffb8bdc6 : 0xff535967);
            setOnClickListener(v -> emit("open_folder", 1, f.directory, 0, true));
        }
        @Override protected void onMeasure(int w, int h) {
            cover.getLayoutParams().height = Math.max(1, MeasureSpec.getSize(w) - getPaddingLeft() - getPaddingRight());
            super.onMeasure(w, h);
        }
    }

    final class Tile extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
        private final Rect bounds = new Rect();
        private final RectF badge = new RectF();
        private Bitmap bitmap;
        private String label;
        private boolean failed;
        Item current;

        Tile() {
            super(activity);
            paint.setTextSize(dp(11));
            paint.setTypeface(Typeface.DEFAULT_BOLD);
            setOnClickListener(v -> {
                if (current != null) activity.startActivity(new Intent(activity, ViewerActivity.class)
                    .setData(current.uri).putExtra("video", current.video));
            });
        }

        void bind(Item item) {
            if (item == current && item != null && bitmap != null) return;
            previews.detach(this);
            current = item;
            setVisibility(item == null ? INVISIBLE : VISIBLE);
            if (item == null) { bitmap = null; return; }
            setContentDescription(item.video ? "Video" : "Photo");
            label = item.video ? "\u25b6 " + item.duration : "";
            previews.bind(this, item);
        }

        void display(Bitmap image) {
            bitmap = image;
            failed = image == null;
            invalidate();
        }

        void pending() {
            bitmap = null;
            failed = false;
            invalidate();
        }

        @Override protected void onDraw(Canvas canvas) {
            if (current == null) return;
            int w = getWidth() - 1, h = getHeight() - 1;
            bounds.set(0, 0, w, h);
            if (bitmap != null) {
                paint.setColor(Color.WHITE);
                canvas.drawBitmap(bitmap, null, bounds, paint);
            } else {
                paint.setColor(dark ? 0xff212326 : 0xffe1e4e8);
                canvas.drawRect(bounds, paint);
                if (failed) {
                    paint.setColor(dark ? 0xffbec3ca : 0xff535967);
                    canvas.drawText("!", w / 2f, h / 2f, paint);
                }
            }
            if (current.video && !current.cover) {
                float x = dp(4), y = h - dp(4);
                badge.set(x, y - dp(17), x + paint.measureText(label) + dp(8), y);
                paint.setColor(0x96000000);
                canvas.drawRoundRect(badge, dp(4), dp(4), paint);
                paint.setColor(Color.WHITE);
                canvas.drawText(label, x + dp(4), y - dp(4), paint);
            }
        }
    }
}
