package cn.mxecy.gtools;

import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;
import android.os.Handler;
import android.os.Looper;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;

/** 书签和历史独立于 WebView 存储。按最近访问排序，同一地址只保留一次。 */
final class BrowserLibrary extends SQLiteOpenHelper {
    static final class Entry {
        final String title;
        final String url;

        Entry(String title, String url) {
            this.title = title;
            this.url = url;
        }

        @Override public String toString() { return title + "\n" + url; }
    }

    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final Handler main = new Handler(Looper.getMainLooper());

    BrowserLibrary(Context context) {
        super(context.getApplicationContext(), "browser.db", null, 1);
    }

    @Override public void onCreate(SQLiteDatabase database) {
        database.execSQL("CREATE TABLE pages (saved INTEGER, url TEXT, title TEXT, UNIQUE(saved, url))");
    }

    @Override public void onUpgrade(SQLiteDatabase database, int from, int to) {}

    void visit(String url, String title) {
        worker.execute(() -> getWritableDatabase().execSQL("INSERT OR REPLACE INTO pages VALUES (0, ?, ?)",
                new String[]{url, title}));
    }

    void bookmark(String original, String url, String title) {
        worker.execute(() -> {
            SQLiteDatabase database = getWritableDatabase();
            database.execSQL("INSERT OR REPLACE INTO pages VALUES (1, ?, ?)", new String[]{url, title});
            if (original != null && !Objects.equals(original, url)) {
                database.delete("pages", "saved=1 AND url=?", new String[]{original});
            }
        });
    }

    void remove(boolean saved, String url) {
        worker.execute(() -> getWritableDatabase().delete("pages", "saved=? AND url=?",
                new String[]{saved ? "1" : "0", url}));
    }

    void clearHistory() {
        worker.execute(() -> getWritableDatabase().delete("pages", "saved=0", null));
    }

    void list(boolean saved, Consumer<List<Entry>> display) {
        worker.execute(() -> {
            List<Entry> entries = new ArrayList<>();
            try (Cursor cursor = getReadableDatabase().rawQuery(
                    "SELECT title, url FROM pages WHERE saved=? ORDER BY rowid DESC", new String[]{saved ? "1" : "0"})) {
                while (cursor.moveToNext()) entries.add(new Entry(cursor.getString(0), cursor.getString(1)));
            }
            main.post(() -> display.accept(entries));
        });
    }

    @Override public void close() {
        worker.execute(super::close);
        worker.shutdown();
    }
}
