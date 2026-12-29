package it.michele.blocconote;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.pdf.PdfDocument;
import android.media.ExifInterface;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.InputFilter;
import android.text.InputType;
import android.text.TextWatcher;
import android.util.Base64;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Set;
import java.util.Date;
import java.util.List;
import java.util.Locale;

import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;

/**
 * Blocco note completamente offline (v1.2.2).
 * Nessuna libreria esterna, nessun permesso: note e immagini nella
 * memoria privata dell'app. PIN unico facoltativo per proteggere
 * singole note; l'app si apre senza PIN.
 */
public class MainActivity extends Activity {

    private static final int REQ_EXPORT_TXT = 42;
    private static final int REQ_EXPORT_PDF = 43;
    private static final int REQ_PICK_IMAGES = 44;
    private static final int REQ_BACKUP = 45;
    private static final int REQ_RESTORE = 46;
    private static final int MAX_PINNED = 3;
    private static final String PREFS = "impostazioni";
    private static final String PREF_THEME = "tema";
    private static final String PREF_PIN_HASH = "pin_hash";
    private static final String PREF_PIN_SALT = "pin_salt";

    // 4 colori (oltre a nessuno): la tavolozza li cicla a ogni tocco.
    // Indici vecchi (5=viola, 6=arancione, rimossi) ricadono su "nessuno".
    private static final int[] COLORS_LIGHT = {0,
            0xFFFFF3B0, 0xFFD8F3DC, 0xFFD6EAF8, 0xFFFADCE6};
    private static final int[] COLORS_DARK = {0,
            0xFF4A4020, 0xFF1E4630, 0xFF1D3A4D, 0xFF4D2436};

    private int cBg, cCard, cText, cMuted, cAccent, cOnAccent, cBorder, cDanger;
    private boolean dark;

    private NotesDb db;
    private SharedPreferences prefs;
    private FrameLayout root;
    private final Handler handler = new Handler(Looper.getMainLooper());

    private List<Note> allNotes = new ArrayList<>();
    private List<Note> shownNotes = new ArrayList<>();
    private NotesAdapter adapter;
    private String query = "";

    private boolean editing = false;
    private long editingId = -1;
    private boolean editingPinned = false;
    private boolean editingProtected = false;
    private int editingColor = 0;
    private long editingUpdated = 0;
    private List<String> editingImages = new ArrayList<>();
    private EditText titleField;
    private EditText bodyField;
    private TextView savedLabel;
    private LinearLayout editorCol;
    private LinearLayout imagesRow;
    private boolean suppressWatcher = false;
    private final Runnable autosave = this::saveCurrentNote;
    private String pendingBackupPin;

    static class Note {
        long id;
        String title;
        String body;
        long created;
        long updated;
        boolean pinned;
        boolean protetta;
        int color;
        List<String> images = new ArrayList<>();
    }

    static class NotesDb extends SQLiteOpenHelper {
        NotesDb(Context ctx) {
            super(ctx, "note.db", null, 2);
        }

        @Override
        public void onCreate(SQLiteDatabase db) {
            db.execSQL("CREATE TABLE note (" +
                    "id INTEGER PRIMARY KEY AUTOINCREMENT," +
                    "titolo TEXT NOT NULL DEFAULT ''," +
                    "testo TEXT NOT NULL DEFAULT ''," +
                    "creata INTEGER NOT NULL," +
                    "modificata INTEGER NOT NULL," +
                    "fissata INTEGER NOT NULL DEFAULT 0," +
                    "protetta INTEGER NOT NULL DEFAULT 0," +
                    "colore INTEGER NOT NULL DEFAULT 0)");
            createImagesTable(db);
        }

        private void createImagesTable(SQLiteDatabase db) {
            db.execSQL("CREATE TABLE IF NOT EXISTS immagini (" +
                    "id INTEGER PRIMARY KEY AUTOINCREMENT," +
                    "nota_id INTEGER NOT NULL," +
                    "file TEXT NOT NULL," +
                    "creata INTEGER NOT NULL)");
        }

        @Override
        public void onUpgrade(SQLiteDatabase db, int oldV, int newV) {
            // Migrazione v1 -> v2 senza perdere le note esistenti.
            if (oldV < 2) {
                addColumnIfMissing(db, "fissata", "INTEGER NOT NULL DEFAULT 0");
                addColumnIfMissing(db, "protetta", "INTEGER NOT NULL DEFAULT 0");
                addColumnIfMissing(db, "colore", "INTEGER NOT NULL DEFAULT 0");
                createImagesTable(db);
            }
        }

        private void addColumnIfMissing(SQLiteDatabase db, String name, String type) {
            boolean exists = false;
            try (Cursor c = db.rawQuery("PRAGMA table_info(note)", null)) {
                while (c.moveToNext()) {
                    if (name.equals(c.getString(1))) exists = true;
                }
            }
            if (!exists) {
                db.execSQL("ALTER TABLE note ADD COLUMN " + name + " " + type);
            }
        }
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        db = new NotesDb(this);
        prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
        applyPalette();
        root = new FrameLayout(this);
        root.setBackgroundColor(cBg);
        if (Build.VERSION.SDK_INT >= 30) {
            getWindow().setDecorFitsSystemWindows(false);
        }
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            int top, bottom, left, right;
            if (Build.VERSION.SDK_INT >= 30) {
                android.graphics.Insets bars =
                        insets.getInsets(WindowInsets.Type.systemBars());
                top = bars.top; bottom = bars.bottom;
                left = bars.left; right = bars.right;
            } else {
                top = insets.getSystemWindowInsetTop();
                bottom = insets.getSystemWindowInsetBottom();
                left = insets.getSystemWindowInsetLeft();
                right = insets.getSystemWindowInsetRight();
            }
            v.setPadding(left, top, right, bottom);
            return insets;
        });
        setContentView(root);
        if (Build.VERSION.SDK_INT >= 33) {
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                    android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT,
                    this::handleBack);
        }
        showList();
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        applyPalette();
        root.setBackgroundColor(cBg);
        redraw();
    }

    private void redraw() {
        if (editing && titleField != null) {
            openEditor(editingId, titleField.getText().toString(),
                    bodyField.getText().toString());
        } else {
            showList();
        }
    }

    @Override
    protected void onPause() {
        super.onPause();
        if (editing) {
            handler.removeCallbacks(autosave);
            saveCurrentNote();
        }
    }

    @Override
    public void onBackPressed() {
        handleBack();
    }

    private void handleBack() {
        if (editing) {
            handler.removeCallbacks(autosave);
            saveCurrentNote();
            cleanupEmptyNote();
            showList();
        } else {
            finish();
        }
    }

    // ---------------------------------------------------------------- tema

    /**
     * Tema scelto: solo "chiaro" o "scuro" (niente più "sistema").
     * Se la preferenza salvata è "sistema" (versioni precedenti) o
     * assente, alla prima apertura si usa il tema di sistema corrente
     * e lo si salva come chiaro/scuro.
     */
    private String currentTheme() {
        String tema = prefs.getString(PREF_THEME, null);
        if ("chiaro".equals(tema) || "scuro".equals(tema)) return tema;
        int mode = getResources().getConfiguration().uiMode
                & Configuration.UI_MODE_NIGHT_MASK;
        tema = mode == Configuration.UI_MODE_NIGHT_YES ? "scuro" : "chiaro";
        prefs.edit().putString(PREF_THEME, tema).apply();
        return tema;
    }

    private void applyPalette() {
        dark = "scuro".equals(currentTheme());
        if (dark) {
            cBg = Color.parseColor("#171A18");
            cCard = Color.parseColor("#222724");
            cText = Color.parseColor("#F0EFE9");
            cMuted = Color.parseColor("#A7AEA8");
            cAccent = Color.parseColor("#7FC8A4");
            cOnAccent = Color.parseColor("#10231A");
            cBorder = Color.parseColor("#333A36");
            cDanger = Color.parseColor("#F0938A");
        } else {
            cBg = Color.parseColor("#FAF7F0");
            cCard = Color.parseColor("#FFFFFF");
            cText = Color.parseColor("#23201A");
            cMuted = Color.parseColor("#7A7466");
            cAccent = Color.parseColor("#2E7D5B");
            cOnAccent = Color.parseColor("#FFFFFF");
            cBorder = Color.parseColor("#E6DFCE");
            cDanger = Color.parseColor("#B3402F");
        }
        getWindow().setStatusBarColor(cBg);
        getWindow().setNavigationBarColor(cBg);
        if (Build.VERSION.SDK_INT >= 23) {
            int flags = getWindow().getDecorView().getSystemUiVisibility();
            if (dark) {
                flags &= ~View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
            } else {
                flags |= View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
            }
            getWindow().getDecorView().setSystemUiVisibility(flags);
        }
    }

    private String themeLabel() {
        return "scuro".equals(currentTheme())
                ? "Tema: scuro" : "Tema: chiaro";
    }

    private void cycleTheme() {
        String next = "chiaro".equals(currentTheme()) ? "scuro" : "chiaro";
        prefs.edit().putString(PREF_THEME, next).apply();
        applyPalette();
        root.setBackgroundColor(cBg);
        redraw();
    }

    private int noteColorBg(int colorIndex, int fallback) {
        if (colorIndex <= 0 || colorIndex >= COLORS_LIGHT.length) return fallback;
        return dark ? COLORS_DARK[colorIndex] : COLORS_LIGHT[colorIndex];
    }

    // ------------------------------------------------------------- helpers

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    private GradientDrawable rounded(int fill, int stroke, int radiusDp) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(fill);
        d.setCornerRadius(dp(radiusDp));
        if (stroke != 0) d.setStroke(dp(1), stroke);
        return d;
    }

    private TextView label(String text, int sp, int color, boolean bold) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextSize(sp);
        tv.setTextColor(color);
        if (bold) tv.setTypeface(Typeface.DEFAULT_BOLD);
        return tv;
    }

    private Button textButton(String text, int color) {
        Button b = new Button(this);
        b.setText(text);
        b.setTextColor(color);
        b.setTextSize(15);
        b.setAllCaps(false);
        b.setBackgroundColor(Color.TRANSPARENT);
        b.setPadding(dp(8), dp(8), dp(8), dp(8));
        b.setMinHeight(dp(48));
        b.setMinWidth(dp(48));
        return b;
    }

    private String formatDate(long millis) {
        return new SimpleDateFormat("d MMM yyyy, HH:mm", Locale.ITALIAN)
                .format(new Date(millis));
    }

    private String displayTitle(Note n) {
        String t = n.title == null ? "" : n.title.trim();
        if (!t.isEmpty()) return t;
        String b = n.body == null ? "" : n.body.trim();
        if (!b.isEmpty()) {
            String first = b.split("\n", 2)[0].trim();
            return first.length() > 60 ? first.substring(0, 60) + "…" : first;
        }
        return "Nota vuota";
    }

    private String preview(Note n) {
        String b = n.body == null ? "" : n.body.trim().replace('\n', ' ');
        if (b.length() > 110) b = b.substring(0, 110) + "…";
        return b;
    }

    private File imagesDir() {
        File dir = new File(getFilesDir(), "immagini");
        if (!dir.exists()) dir.mkdirs();
        return dir;
    }

    private Bitmap decodeSampled(File file, int maxSide) {
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        BitmapFactory.decodeFile(file.getAbsolutePath(), bounds);
        int sample = 1;
        while (Math.max(bounds.outWidth, bounds.outHeight) / (sample * 2) >= maxSide) {
            sample *= 2;
        }
        BitmapFactory.Options opts = new BitmapFactory.Options();
        opts.inSampleSize = sample;
        return BitmapFactory.decodeFile(file.getAbsolutePath(), opts);
    }

    // ----------------------------------------------------------------- PIN
    // Un unico PIN di 4 cifre, condiviso da tutte le note protette.
    // Salvato solo come hash PBKDF2 con salt casuale, mai in chiaro.

    private boolean pinIsSet() {
        return prefs.getString(PREF_PIN_HASH, null) != null;
    }

    private byte[] hashPin(String pin, byte[] salt) {
        try {
            PBEKeySpec spec = new PBEKeySpec(pin.toCharArray(), salt, 60000, 256);
            return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
                    .generateSecret(spec).getEncoded();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private void storePin(String pin) {
        byte[] salt = new byte[16];
        new SecureRandom().nextBytes(salt);
        prefs.edit()
                .putString(PREF_PIN_SALT, Base64.encodeToString(salt, Base64.NO_WRAP))
                .putString(PREF_PIN_HASH,
                        Base64.encodeToString(hashPin(pin, salt), Base64.NO_WRAP))
                .apply();
    }

    private boolean checkPin(String pin) {
        String hashB64 = prefs.getString(PREF_PIN_HASH, null);
        String saltB64 = prefs.getString(PREF_PIN_SALT, null);
        if (hashB64 == null || saltB64 == null || pin == null) return false;
        byte[] salt = Base64.decode(saltB64, Base64.NO_WRAP);
        byte[] expected = Base64.decode(hashB64, Base64.NO_WRAP);
        return MessageDigest.isEqual(expected, hashPin(pin, salt));
    }

    private EditText pinField(String hint) {
        EditText field = new EditText(this);
        field.setHint(hint);
        field.setTextSize(22);
        field.setGravity(Gravity.CENTER);
        field.setInputType(InputType.TYPE_CLASS_NUMBER
                | InputType.TYPE_NUMBER_VARIATION_PASSWORD);
        field.setFilters(new InputFilter[]{new InputFilter.LengthFilter(4)});
        field.setTextColor(cText);
        field.setHintTextColor(cMuted);
        field.setBackground(rounded(cCard, cBorder, 12));
        field.setPadding(dp(16), dp(12), dp(16), dp(12));
        return field;
    }


    /** Builder dialoghi con tema coerente chiaro/scuro scelto nell'app. */
    private AlertDialog.Builder dialogBuilder() {
        return new AlertDialog.Builder(this,
                dark ? R.style.DialogThemeDark : R.style.DialogThemeLight);
    }

    private LinearLayout dialogCol(View... views) {
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(dp(24), dp(8), dp(24), dp(4));
        for (View v : views) {
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.topMargin = dp(8);
            col.addView(v, lp);
        }
        return col;
    }

    private interface PinCallback {
        void onPin(String pin);
    }

    /** Chiede il PIN attuale; chiama il callback solo se è corretto. */
    private void promptCurrentPin(String title, String message, Runnable onOk) {
        EditText field = pinField("PIN");
        TextView error = label("", 14, cDanger, false);
        AlertDialog dialog = dialogBuilder()
                .setTitle(title)
                .setView(dialogCol(label(message, 15, cText, false), field, error))
                .setNegativeButton("Annulla", null)
                .setPositiveButton("Conferma", null)
                .create();
        dialog.setOnShowListener(d -> dialog.getButton(AlertDialog.BUTTON_POSITIVE)
                .setOnClickListener(v -> {
                    if (checkPin(field.getText().toString())) {
                        dialog.dismiss();
                        onOk.run();
                    } else {
                        error.setText("PIN errato, riprova.");
                        field.setText("");
                    }
                }));
        dialog.show();
        field.requestFocus();
    }

    /** Imposta (o cambia) il PIN unico: nuovo PIN + conferma. */
    private void promptNewPin(String title, PinCallback onSet) {
        EditText first = pinField("Nuovo PIN (4 cifre)");
        EditText second = pinField("Ripeti il PIN");
        TextView error = label("", 14, cDanger, false);
        AlertDialog dialog = dialogBuilder()
                .setTitle(title)
                .setView(dialogCol(
                        label("Questo PIN varrà per tutte le note protette. "
                                + "Se lo dimentichi, le note protette non "
                                + "saranno recuperabili.", 15, cText, false),
                        first, second, error))
                .setNegativeButton("Annulla", null)
                .setPositiveButton("Salva PIN", null)
                .create();
        dialog.setOnShowListener(d -> dialog.getButton(AlertDialog.BUTTON_POSITIVE)
                .setOnClickListener(v -> {
                    String a = first.getText().toString();
                    String b = second.getText().toString();
                    if (!a.matches("\\d{4}")) {
                        error.setText("Il PIN deve avere esattamente 4 cifre.");
                    } else if (!a.equals(b)) {
                        error.setText("I due PIN non coincidono, riprova.");
                        second.setText("");
                    } else {
                        dialog.dismiss();
                        onSet.onPin(a);
                    }
                }));
        dialog.show();
        first.requestFocus();
    }

    // --------------------------------------------------------------- elenco

    private void loadNotes() {
        allNotes = new ArrayList<>();
        SQLiteDatabase d = db.getReadableDatabase();
        try (Cursor c = d.query("note",
                new String[]{"id", "titolo", "testo", "modificata", "creata",
                        "fissata", "protetta", "colore"},
                null, null, null, null, "fissata DESC, modificata DESC")) {
            // Indici per nome, non per posizione: con gli indici numerici
            // un riordino delle colonne sopra scalava fissata/protetta/
            // colore/creata di uno (bug 1.2.1: note sempre "fissate" in
            // elenco e stato protetta letto dalla colonna fissata).
            int iId = c.getColumnIndexOrThrow("id");
            int iTitolo = c.getColumnIndexOrThrow("titolo");
            int iTesto = c.getColumnIndexOrThrow("testo");
            int iModificata = c.getColumnIndexOrThrow("modificata");
            int iCreata = c.getColumnIndexOrThrow("creata");
            int iFissata = c.getColumnIndexOrThrow("fissata");
            int iProtetta = c.getColumnIndexOrThrow("protetta");
            int iColore = c.getColumnIndexOrThrow("colore");
            while (c.moveToNext()) {
                Note n = new Note();
                n.id = c.getLong(iId);
                n.title = c.getString(iTitolo);
                n.body = c.getString(iTesto);
                n.updated = c.getLong(iModificata);
                n.created = c.getLong(iCreata);
                n.pinned = c.getInt(iFissata) != 0;
                n.protetta = c.getInt(iProtetta) != 0;
                n.color = c.getInt(iColore);
                allNotes.add(n);
            }
        }
        try (Cursor c = d.query("immagini",
                new String[]{"nota_id", "file"},
                null, null, null, null, "id ASC")) {
            while (c.moveToNext()) {
                long noteId = c.getLong(0);
                for (Note n : allNotes) {
                    if (n.id == noteId) n.images.add(c.getString(1));
                }
            }
        }
        applyFilter();
    }

    private void applyFilter() {
        shownNotes = new ArrayList<>();
        String q = query.trim().toLowerCase(Locale.ITALIAN);
        for (Note n : allNotes) {
            if (q.isEmpty()) {
                shownNotes.add(n);
            } else if (!n.protetta
                    && (displayTitle(n).toLowerCase(Locale.ITALIAN).contains(q)
                        || (n.body != null
                            && n.body.toLowerCase(Locale.ITALIAN).contains(q)))) {
                // Il testo delle note protette non emerge mai nella ricerca.
                shownNotes.add(n);
            }
        }
        if (adapter != null) adapter.notifyDataSetChanged();
    }

    private int pinnedCountExcept(long exceptId) {
        int count = 0;
        SQLiteDatabase d = db.getReadableDatabase();
        try (Cursor c = d.rawQuery(
                "SELECT COUNT(*) FROM note WHERE fissata=1 AND id<>?",
                new String[]{String.valueOf(exceptId)})) {
            if (c.moveToFirst()) count = c.getInt(0);
        }
        return count;
    }

    /** Fissa/sfissa una nota. Restituisce false se ci sono già 3 fissate. */
    private boolean setPinned(long id, boolean pinned) {
        if (pinned && pinnedCountExcept(id) >= MAX_PINNED) {
            dialogBuilder()
                    .setTitle("Massimo 3 note fissate")
                    .setMessage("Hai già 3 note fissate in alto. "
                            + "Per fissarne un'altra, prima sfissane una.")
                    .setPositiveButton("Ho capito", null)
                    .show();
            return false;
        }
        ContentValues values = new ContentValues();
        values.put("fissata", pinned ? 1 : 0);
        db.getWritableDatabase().update("note", values, "id=?",
                new String[]{String.valueOf(id)});
        return true;
    }

    private void showList() {
        editing = false;
        editingId = -1;
        loadNotes();

        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(dp(20), dp(14), dp(20), dp(14));

        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.addView(label("Blocco note", 28, cText, true),
                new LinearLayout.LayoutParams(
                        0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        Button themeBtn = textButton(themeLabel(), cAccent);
        themeBtn.setContentDescription("Cambia tema chiaro o scuro");
        themeBtn.setOnClickListener(v -> cycleTheme());
        header.addView(themeBtn);
        Button menuBtn = textButton("⋮", cText);
        menuBtn.setTextSize(22);
        menuBtn.setContentDescription("Menu: backup e ripristino");
        menuBtn.setOnClickListener(v -> showMainMenu());
        header.addView(menuBtn);
        col.addView(header);

        TextView sub = label(allNotes.size() == 1
                ? "1 nota · salvata solo su questo telefono"
                : allNotes.size() + " note · salvate solo su questo telefono",
                14, cMuted, false);
        sub.setPadding(0, dp(2), 0, dp(14));
        col.addView(sub);

        EditText search = new EditText(this);
        search.setHint("Cerca nelle note…");
        search.setTextSize(16);
        search.setTextColor(cText);
        search.setHintTextColor(cMuted);
        search.setSingleLine(true);
        search.setBackground(rounded(cCard, cBorder, 14));
        search.setPadding(dp(16), dp(12), dp(16), dp(12));
        search.setContentDescription("Cerca nelle note");
        if (!query.isEmpty()) {
            search.setText(query);
            search.setSelection(query.length());
        }
        search.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void afterTextChanged(Editable s) {
                query = s.toString();
                applyFilter();
            }
        });
        col.addView(search, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));

        ListView list = new ListView(this);
        list.setDivider(null);
        list.setDividerHeight(dp(10));
        list.setPadding(0, dp(14), 0, dp(14));
        list.setClipToPadding(false);
        adapter = new NotesAdapter();
        list.setAdapter(adapter);
        list.setOnItemClickListener((parent, view, pos, id) -> {
            Note n = shownNotes.get(pos);
            if (n.protetta) {
                promptCurrentPin("🔒 Nota protetta",
                        "Inserisci il PIN per aprire questa nota.",
                        () -> openEditor(n.id, n.title, n.body));
            } else {
                openEditor(n.id, n.title, n.body);
            }
        });
        list.setOnItemLongClickListener((parent, view, pos, id) -> {
            Note n = shownNotes.get(pos);
            String[] options = {
                    n.pinned ? "Sfissa dalla cima" : "📌 Fissa in alto",
                    n.protetta ? "🔓 Rimuovi protezione" : "🔒 Proteggi",
                    "🗑️ Elimina nota"};
            dialogBuilder()
                    .setTitle(n.protetta ? "🔒 Nota protetta" : displayTitle(n))
                    .setItems(options, (dialog, which) -> {
                        if (which == 0) {
                            if (setPinned(n.id, !n.pinned)) showList();
                        } else if (which == 1) {
                            toggleProtectionFromList(n);
                        } else if (n.protetta) {
                            promptCurrentPin("🔒 Nota protetta",
                                    "Inserisci il PIN per eliminare questa nota.",
                                    () -> confirmDelete(n.id, this::showList));
                        } else {
                            confirmDelete(n.id, this::showList);
                        }
                    })
                    .show();
            return true;
        });

        TextView empty = label(query.trim().isEmpty()
                ? "Nessuna nota per ora.\nTocca «+ Nuova nota» per iniziare."
                : "Nessuna nota trovata per questa ricerca.",
                16, cMuted, false);
        empty.setGravity(Gravity.CENTER);
        empty.setPadding(dp(16), dp(32), dp(16), dp(32));
        list.setEmptyView(empty);

        FrameLayout middle = new FrameLayout(this);
        middle.addView(list, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));
        middle.addView(empty, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER));
        col.addView(middle, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        Button newBtn = new Button(this);
        newBtn.setText("+  Nuova nota");
        newBtn.setTextSize(17);
        newBtn.setAllCaps(false);
        newBtn.setTextColor(cOnAccent);
        newBtn.setTypeface(Typeface.DEFAULT_BOLD);
        newBtn.setBackground(rounded(cAccent, 0, 16));
        newBtn.setPadding(dp(16), dp(14), dp(16), dp(14));
        newBtn.setOnClickListener(v -> openEditor(-1, "", ""));
        col.addView(newBtn, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));

        root.removeAllViews();
        root.addView(col, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));
    }

    /**
     * Menu principale (tasto ⋮ in alto a destra): azioni usate di rado,
     * così in basso resta solo "+ Nuova nota" come azione principale.
     * Per aggiungere una voce futura basta aggiungere una coppia
     * etichetta/azione agli array qui sotto.
     */
    private void showMainMenu() {
        String[] labels = {"💾 Backup", "↩️ Ripristina"};
        Runnable[] actions = {this::startBackup, this::startRestore};
        dialogBuilder()
                .setTitle("Menu")
                .setItems(labels, (dialog, which) -> actions[which].run())
                .show();
    }

    private class NotesAdapter extends BaseAdapter {
        @Override public int getCount() { return shownNotes.size(); }
        @Override public Object getItem(int pos) { return shownNotes.get(pos); }
        @Override public long getItemId(int pos) { return shownNotes.get(pos).id; }

        @Override
        public View getView(int pos, View convertView, ViewGroup parent) {
            Note n = shownNotes.get(pos);
            LinearLayout card = new LinearLayout(MainActivity.this);
            card.setOrientation(LinearLayout.HORIZONTAL);
            card.setGravity(Gravity.CENTER_VERTICAL);
            card.setBackground(rounded(noteColorBg(n.color, cCard), cBorder, 16));
            card.setPadding(dp(16), dp(14), dp(16), dp(14));

            LinearLayout texts = new LinearLayout(MainActivity.this);
            texts.setOrientation(LinearLayout.VERTICAL);

            String titleText = n.protetta
                    ? "🔒 Nota protetta"
                    : (n.pinned ? "📌 " : "") + displayTitle(n);
            if (n.protetta && n.pinned) titleText = "📌 " + titleText;
            TextView t = label(titleText, 17, cText, true);
            t.setMaxLines(1);
            t.setEllipsize(android.text.TextUtils.TruncateAt.END);
            texts.addView(t);

            if (!n.protetta) {
                String p = preview(n);
                if (!p.isEmpty()) {
                    TextView b = label(p, 15, cMuted, false);
                    b.setMaxLines(2);
                    b.setEllipsize(android.text.TextUtils.TruncateAt.END);
                    b.setPadding(0, dp(4), 0, 0);
                    texts.addView(b);
                }
            }

            TextView d = label(formatDate(n.updated)
                    + (!n.protetta && !n.images.isEmpty()
                        ? "  ·  🖼️ " + n.images.size() : ""),
                    13, cMuted, false);
            d.setPadding(0, dp(8), 0, 0);
            texts.addView(d);
            card.addView(texts, new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            if (!n.protetta && !n.images.isEmpty()) {
                Bitmap thumb = decodeSampled(
                        new File(imagesDir(), n.images.get(0)), 160);
                if (thumb != null) {
                    ImageView iv = new ImageView(MainActivity.this);
                    iv.setImageBitmap(thumb);
                    iv.setScaleType(ImageView.ScaleType.CENTER_CROP);
                    iv.setContentDescription("Immagine della nota");
                    LinearLayout.LayoutParams lp =
                            new LinearLayout.LayoutParams(dp(56), dp(56));
                    lp.leftMargin = dp(12);
                    card.addView(iv, lp);
                }
            }
            return card;
        }
    }

    // --------------------------------------------------------------- editor

    private void openEditor(long id, String title, String body) {
        editing = true;
        editingId = id;
        // Stato della nota dal DB (per una nota nuova: valori di default).
        editingPinned = false;
        editingProtected = false;
        editingColor = 0;
        editingUpdated = System.currentTimeMillis();
        editingImages = new ArrayList<>();
        if (id >= 0) {
            SQLiteDatabase d = db.getReadableDatabase();
            try (Cursor c = d.query("note",
                    new String[]{"fissata", "protetta", "colore", "modificata"},
                    "id=?", new String[]{String.valueOf(id)},
                    null, null, null)) {
                if (c.moveToFirst()) {
                    editingPinned =
                            c.getInt(c.getColumnIndexOrThrow("fissata")) != 0;
                    editingProtected =
                            c.getInt(c.getColumnIndexOrThrow("protetta")) != 0;
                    editingColor = c.getInt(c.getColumnIndexOrThrow("colore"));
                    editingUpdated =
                            c.getLong(c.getColumnIndexOrThrow("modificata"));
                }
            }
            try (Cursor c = d.query("immagini", new String[]{"file"},
                    "nota_id=?", new String[]{String.valueOf(id)},
                    null, null, "id ASC")) {
                while (c.moveToNext()) editingImages.add(c.getString(0));
            }
        }

        editorCol = new LinearLayout(this);
        editorCol.setOrientation(LinearLayout.VERTICAL);
        editorCol.setPadding(dp(16), dp(10), dp(16), dp(14));
        editorCol.setBackgroundColor(noteColorBg(editingColor, cBg));

        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);

        Button back = textButton("‹ Note", cAccent);
        back.setContentDescription("Torna all'elenco delle note");
        back.setOnClickListener(v -> onBackPressed());
        bar.addView(back);
        bar.addView(new View(this), new LinearLayout.LayoutParams(0, 1, 1f));

        // Larghezze fisse e compatte: con le larghezze automatiche dei
        // Button l'ultimo tasto (lucchetto) finiva fuori schermo.
        Button pinBtn = textButton(editingPinned ? "📌" : "📍", cAccent);
        pinBtn.setTextSize(19);
        pinBtn.setPadding(0, dp(8), 0, dp(8));
        pinBtn.setMinWidth(0);
        pinBtn.setContentDescription(editingPinned
                ? "Sfissa la nota dalla cima" : "Fissa la nota in alto");
        pinBtn.setOnClickListener(v -> togglePinCurrent());
        bar.addView(pinBtn, new LinearLayout.LayoutParams(
                dp(44), ViewGroup.LayoutParams.WRAP_CONTENT));

        Button colorBtn = textButton("🎨", cAccent);
        colorBtn.setTextSize(19);
        colorBtn.setPadding(0, dp(8), 0, dp(8));
        colorBtn.setMinWidth(0);
        colorBtn.setContentDescription("Cambia colore della nota");
        colorBtn.setOnClickListener(v -> cycleColor());
        bar.addView(colorBtn, new LinearLayout.LayoutParams(
                dp(44), ViewGroup.LayoutParams.WRAP_CONTENT));

        Button imageBtn = textButton("🖼️", cAccent);
        imageBtn.setTextSize(19);
        imageBtn.setPadding(0, dp(8), 0, dp(8));
        imageBtn.setMinWidth(0);
        imageBtn.setContentDescription("Aggiungi un'immagine alla nota");
        imageBtn.setOnClickListener(v -> pickImages());
        bar.addView(imageBtn, new LinearLayout.LayoutParams(
                dp(44), ViewGroup.LayoutParams.WRAP_CONTENT));

        // Etichetta esplicita "PIN": la sola emoji non si capiva.
        Button lockBtn = textButton(
                editingProtected ? "🔒 PIN" : "🔓 PIN", cAccent);
        lockBtn.setTextSize(15);
        lockBtn.setPadding(0, dp(8), 0, dp(8));
        lockBtn.setMinWidth(0);
        lockBtn.setContentDescription(editingProtected
                ? "Nota protetta con PIN: opzioni di protezione"
                : "Proteggi la nota con PIN");
        lockBtn.setOnClickListener(v -> lockOptions());
        bar.addView(lockBtn, new LinearLayout.LayoutParams(
                dp(72), ViewGroup.LayoutParams.WRAP_CONTENT));
        editorCol.addView(bar);

        LinearLayout bar2 = new LinearLayout(this);
        bar2.setOrientation(LinearLayout.HORIZONTAL);
        bar2.setGravity(Gravity.CENTER_VERTICAL);
        Button share = textButton("Condividi", cAccent);
        share.setOnClickListener(v -> shareCurrent());
        bar2.addView(share);
        Button exportTxt = textButton("Esporta .txt", cAccent);
        exportTxt.setContentDescription("Esporta la nota come file di testo");
        exportTxt.setOnClickListener(v -> exportCurrent(REQ_EXPORT_TXT));
        bar2.addView(exportTxt);
        Button exportPdf = textButton("Esporta PDF", cAccent);
        exportPdf.setContentDescription("Esporta la nota come PDF");
        exportPdf.setOnClickListener(v -> exportCurrent(REQ_EXPORT_PDF));
        bar2.addView(exportPdf);
        bar2.addView(new View(this), new LinearLayout.LayoutParams(0, 1, 1f));
        Button del = textButton("🗑️", cDanger);
        del.setTextSize(20);
        del.setContentDescription("Elimina nota");
        del.setOnClickListener(v -> {
            if (editingId < 0) {
                showList();
            } else {
                confirmDelete(editingId, this::showList);
            }
        });
        bar2.addView(del);
        editorCol.addView(bar2);

        savedLabel = label(id < 0 ? "Nuova nota" : "Salvata sul telefono",
                13, cMuted, false);
        savedLabel.setPadding(dp(10), 0, dp(10), dp(6));
        editorCol.addView(savedLabel);

        ScrollView scroll = new ScrollView(this);
        LinearLayout inner = new LinearLayout(this);
        inner.setOrientation(LinearLayout.VERTICAL);

        titleField = new EditText(this);
        titleField.setHint("Titolo");
        titleField.setTextSize(24);
        titleField.setTypeface(Typeface.DEFAULT_BOLD);
        titleField.setTextColor(cText);
        titleField.setHintTextColor(cMuted);
        titleField.setBackgroundColor(Color.TRANSPARENT);
        titleField.setPadding(dp(10), dp(10), dp(10), dp(6));
        titleField.setSingleLine(false);
        titleField.setMaxLines(3);
        titleField.setInputType(InputType.TYPE_CLASS_TEXT
                | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
                | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        inner.addView(titleField);

        imagesRow = new LinearLayout(this);
        imagesRow.setOrientation(LinearLayout.HORIZONTAL);
        HorizontalScrollView imagesScroll = new HorizontalScrollView(this);
        imagesScroll.setHorizontalScrollBarEnabled(false);
        imagesScroll.addView(imagesRow);
        inner.addView(imagesScroll);
        refreshImagesRow();

        bodyField = new EditText(this);
        bodyField.setHint("Scrivi qui…");
        bodyField.setTextSize(17);
        bodyField.setTextColor(cText);
        bodyField.setHintTextColor(cMuted);
        bodyField.setBackgroundColor(Color.TRANSPARENT);
        bodyField.setPadding(dp(10), dp(6), dp(10), dp(10));
        bodyField.setGravity(Gravity.TOP | Gravity.START);
        bodyField.setMinHeight(dp(320));
        bodyField.setInputType(InputType.TYPE_CLASS_TEXT
                | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
                | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        inner.addView(bodyField);

        scroll.addView(inner);
        editorCol.addView(scroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        suppressWatcher = true;
        titleField.setText(title == null ? "" : title);
        bodyField.setText(body == null ? "" : body);
        suppressWatcher = false;

        TextWatcher watcher = new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void afterTextChanged(Editable s) {
                if (suppressWatcher) return;
                savedLabel.setText("Salvataggio…");
                handler.removeCallbacks(autosave);
                handler.postDelayed(autosave, 600);
            }
        };
        titleField.addTextChangedListener(watcher);
        bodyField.addTextChangedListener(watcher);

        root.removeAllViews();
        root.addView(editorCol, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));

        if (id < 0) titleField.requestFocus();
    }

    private void refreshImagesRow() {
        if (imagesRow == null) return;
        imagesRow.removeAllViews();
        for (String fileName : editingImages) {
            Bitmap bmp = decodeSampled(new File(imagesDir(), fileName), 400);
            if (bmp == null) continue;
            FrameLayout cell = new FrameLayout(this);
            ImageView iv = new ImageView(this);
            iv.setImageBitmap(bmp);
            iv.setScaleType(ImageView.ScaleType.CENTER_CROP);
            iv.setContentDescription(
                    "Immagine della nota. Tieni premuto per eliminarla");
            iv.setLongClickable(true);
            iv.setOnLongClickListener(v -> {
                showImageOptions(fileName);
                return true;
            });
            cell.addView(iv, new FrameLayout.LayoutParams(dp(140), dp(140)));
            LinearLayout.LayoutParams cellLp =
                    new LinearLayout.LayoutParams(dp(140), dp(140));
            cellLp.setMargins(dp(10), dp(8), dp(2), dp(8));
            imagesRow.addView(cell, cellLp);
        }
    }

    private void showImageOptions(String fileName) {
        dialogBuilder()
                .setItems(new CharSequence[]{"🗑️ Elimina immagine"},
                        (dialog, which) -> confirmRemoveImage(fileName))
                .show();
    }

    private void confirmRemoveImage(String fileName) {
        dialogBuilder()
                .setTitle("Rimuovere questa immagine?")
                .setMessage("L'immagine verrà rimossa dalla nota.")
                .setNegativeButton("Annulla", null)
                .setPositiveButton("🗑️ Rimuovi", (dialog, which) -> {
                    db.getWritableDatabase().delete("immagini",
                            "nota_id=? AND file=?",
                            new String[]{String.valueOf(editingId), fileName});
                    new File(imagesDir(), fileName).delete();
                    editingImages.remove(fileName);
                    refreshImagesRow();
                    Toast.makeText(this, "Immagine rimossa",
                            Toast.LENGTH_SHORT).show();
                })
                .show();
    }

    /** Crea la riga della nota se non esiste ancora (es. aggiunta immagine). */
    private void ensureNoteRow() {
        if (editingId >= 0) return;
        long now = System.currentTimeMillis();
        ContentValues values = new ContentValues();
        values.put("titolo", titleField.getText().toString());
        values.put("testo", bodyField.getText().toString());
        values.put("creata", now);
        values.put("modificata", now);
        values.put("fissata", editingPinned ? 1 : 0);
        values.put("protetta", editingProtected ? 1 : 0);
        values.put("colore", editingColor);
        editingId = db.getWritableDatabase().insert("note", null, values);
        editingUpdated = now;
    }

    private void saveCurrentNote() {
        if (!editing || titleField == null || bodyField == null) return;
        String title = titleField.getText().toString();
        String body = bodyField.getText().toString();
        if (editingId < 0 && title.trim().isEmpty() && body.trim().isEmpty()) {
            savedLabel.setText("Nuova nota");
            return;
        }
        long now = System.currentTimeMillis();
        ContentValues values = new ContentValues();
        values.put("titolo", title);
        values.put("testo", body);
        values.put("modificata", now);
        SQLiteDatabase d = db.getWritableDatabase();
        if (editingId < 0) {
            values.put("creata", now);
            values.put("fissata", editingPinned ? 1 : 0);
            values.put("protetta", editingProtected ? 1 : 0);
            values.put("colore", editingColor);
            editingId = d.insert("note", null, values);
        } else {
            d.update("note", values, "id=?",
                    new String[]{String.valueOf(editingId)});
        }
        editingUpdated = now;
        savedLabel.setText("Salvata automaticamente · " + formatDate(now));
    }

    private void cleanupEmptyNote() {
        if (editingId >= 0 && editingImages.isEmpty()
                && titleField != null && bodyField != null
                && titleField.getText().toString().trim().isEmpty()
                && bodyField.getText().toString().trim().isEmpty()) {
            deleteNote(editingId);
        }
    }

    private void deleteNote(long id) {
        SQLiteDatabase d = db.getWritableDatabase();
        try (Cursor c = d.query("immagini", new String[]{"file"},
                "nota_id=?", new String[]{String.valueOf(id)},
                null, null, null)) {
            while (c.moveToNext()) {
                new File(imagesDir(), c.getString(0)).delete();
            }
        }
        d.delete("immagini", "nota_id=?", new String[]{String.valueOf(id)});
        d.delete("note", "id=?", new String[]{String.valueOf(id)});
    }

    private void confirmDelete(long id, Runnable after) {
        dialogBuilder()
                .setTitle("Eliminare questa nota?")
                .setMessage("La nota e le sue immagini verranno cancellate. "
                        + "Non è possibile recuperarla.")
                .setNegativeButton("Annulla", null)
                .setPositiveButton("🗑️ Elimina", (dialog, which) -> {
                    handler.removeCallbacks(autosave);
                    deleteNote(id);
                    editing = false;
                    editingId = -1;
                    Toast.makeText(this, "Nota eliminata",
                            Toast.LENGTH_SHORT).show();
                    after.run();
                })
                .show();
    }

    // ------------------------------------------- fissa / colore / protezione

    private void togglePinCurrent() {
        handler.removeCallbacks(autosave);
        ensureNoteRow();
        boolean target = !editingPinned;
        if (setPinned(editingId, target)) {
            editingPinned = target;
            Toast.makeText(this, target
                    ? "📌 Nota fissata in alto" : "Nota sfissata",
                    Toast.LENGTH_SHORT).show();
            redraw();
        }
    }

    private void cycleColor() {
        // Colori rimossi (indici fuori intervallo) contano come "nessuno".
        int current = (editingColor >= 0 && editingColor < COLORS_LIGHT.length)
                ? editingColor : 0;
        editingColor = (current + 1) % COLORS_LIGHT.length;
        ensureNoteRow();
        ContentValues values = new ContentValues();
        values.put("colore", editingColor);
        db.getWritableDatabase().update("note", values, "id=?",
                new String[]{String.valueOf(editingId)});
        if (editorCol != null) {
            editorCol.setBackgroundColor(noteColorBg(editingColor, cBg));
        }
    }

    private void updateProtectedFlag(long id, boolean protetta) {
        ContentValues values = new ContentValues();
        values.put("protetta", protetta ? 1 : 0);
        db.getWritableDatabase().update("note", values, "id=?",
                new String[]{String.valueOf(id)});
    }

    private void setProtectedFlag(boolean protetta) {
        ensureNoteRow();
        editingProtected = protetta;
        updateProtectedFlag(editingId, protetta);
        redraw();
    }

    /** Proteggi/rimuovi protezione dal menu a pressione prolungata. */
    private void toggleProtectionFromList(Note n) {
        if (n.protetta) {
            promptCurrentPin("Rimuovi protezione",
                    "Inserisci il PIN per rimuovere la protezione "
                            + "da questa nota.",
                    () -> {
                        updateProtectedFlag(n.id, false);
                        Toast.makeText(this, "Protezione rimossa",
                                Toast.LENGTH_SHORT).show();
                        showList();
                    });
        } else if (!pinIsSet()) {
            // Prima nota protetta: si imposta il PIN unico.
            promptNewPin("Imposta il PIN", pin -> {
                storePin(pin);
                updateProtectedFlag(n.id, true);
                Toast.makeText(this,
                        "🔒 Nota protetta con il PIN unico",
                        Toast.LENGTH_SHORT).show();
                showList();
            });
        } else {
            dialogBuilder()
                    .setTitle("Proteggere questa nota?")
                    .setMessage("Per aprirla servirà il PIN unico "
                            + "che hai già impostato, lo stesso per "
                            + "tutte le note protette.")
                    .setNegativeButton("Annulla", null)
                    .setPositiveButton("🔒 Proteggi", (dialog, which) -> {
                        updateProtectedFlag(n.id, true);
                        Toast.makeText(this, "🔒 Nota protetta",
                                Toast.LENGTH_SHORT).show();
                        showList();
                    })
                    .show();
        }
    }

    private void lockOptions() {
        handler.removeCallbacks(autosave);
        saveCurrentNote();
        if (!editingProtected) {
            if (!pinIsSet()) {
                // Prima nota protetta: si imposta il PIN unico.
                promptNewPin("Imposta il PIN", pin -> {
                    storePin(pin);
                    setProtectedFlag(true);
                    Toast.makeText(this,
                            "🔒 Nota protetta con il PIN unico",
                            Toast.LENGTH_SHORT).show();
                });
            } else {
                dialogBuilder()
                        .setTitle("Proteggere questa nota?")
                        .setMessage("Per aprirla servirà il PIN unico "
                                + "che hai già impostato, lo stesso per "
                                + "tutte le note protette.")
                        .setNegativeButton("Annulla", null)
                        .setPositiveButton("🔒 Proteggi", (dialog, which) -> {
                            setProtectedFlag(true);
                            Toast.makeText(this, "🔒 Nota protetta",
                                    Toast.LENGTH_SHORT).show();
                        })
                        .show();
            }
        } else {
            String[] options = {
                    "Rimuovi la protezione da questa nota",
                    "Cambia PIN (per tutte le note protette)"};
            dialogBuilder()
                    .setTitle("🔒 Nota protetta")
                    .setItems(options, (dialog, which) -> {
                        if (which == 0) {
                            promptCurrentPin("Rimuovi protezione",
                                    "Inserisci il PIN per rimuovere la "
                                            + "protezione da questa nota.",
                                    () -> {
                                        setProtectedFlag(false);
                                        Toast.makeText(this,
                                                "Protezione rimossa",
                                                Toast.LENGTH_SHORT).show();
                                    });
                        } else {
                            promptCurrentPin("Cambia PIN",
                                    "Inserisci il PIN attuale.",
                                    () -> promptNewPin("Nuovo PIN unico", pin -> {
                                        storePin(pin);
                                        Toast.makeText(this,
                                                "PIN cambiato per tutte le "
                                                        + "note protette",
                                                Toast.LENGTH_SHORT).show();
                                    }));
                        }
                    })
                    .show();
        }
    }

    // -------------------------------------------------------------- immagini

    private void pickImages() {
        handler.removeCallbacks(autosave);
        ensureNoteRow();
        saveCurrentNote();
        Intent intent;
        if (Build.VERSION.SDK_INT >= 33) {
            // Selettore foto di sistema: nessun permesso richiesto.
            intent = new Intent(android.provider.MediaStore.ACTION_PICK_IMAGES);
            intent.setType("image/*");
            intent.putExtra(android.provider.MediaStore.EXTRA_PICK_IMAGES_MAX, 10);
        } else {
            intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            intent.addCategory(Intent.CATEGORY_OPENABLE);
            intent.setType("image/*");
            intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
        }
        startActivityForResult(intent, REQ_PICK_IMAGES);
    }

    /** Copia l'immagine nella memoria privata, ridimensionata e compressa. */
    private String importImage(Uri uri) throws Exception {
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        try (InputStream in = getContentResolver().openInputStream(uri)) {
            BitmapFactory.decodeStream(in, null, bounds);
        }
        int sample = 1;
        while (Math.max(bounds.outWidth, bounds.outHeight) / (sample * 2) >= 1600) {
            sample *= 2;
        }
        BitmapFactory.Options opts = new BitmapFactory.Options();
        opts.inSampleSize = sample;
        Bitmap bmp;
        try (InputStream in = getContentResolver().openInputStream(uri)) {
            bmp = BitmapFactory.decodeStream(in, null, opts);
        }
        if (bmp == null) throw new IllegalStateException("immagine non leggibile");

        // Raddrizza secondo l'orientamento EXIF, se presente.
        try (InputStream in = getContentResolver().openInputStream(uri)) {
            if (in != null) {
                int orientation = new ExifInterface(in).getAttributeInt(
                        ExifInterface.TAG_ORIENTATION,
                        ExifInterface.ORIENTATION_NORMAL);
                Matrix matrix = new Matrix();
                if (orientation == ExifInterface.ORIENTATION_ROTATE_90) {
                    matrix.postRotate(90);
                } else if (orientation == ExifInterface.ORIENTATION_ROTATE_180) {
                    matrix.postRotate(180);
                } else if (orientation == ExifInterface.ORIENTATION_ROTATE_270) {
                    matrix.postRotate(270);
                }
                if (!matrix.isIdentity()) {
                    bmp = Bitmap.createBitmap(bmp, 0, 0,
                            bmp.getWidth(), bmp.getHeight(), matrix, true);
                }
            }
        } catch (Exception ignored) {
            // Senza EXIF l'immagine resta com'è.
        }

        String fileName = "img_" + System.currentTimeMillis() + "_"
                + (int) (Math.random() * 100000) + ".jpg";
        File dest = new File(imagesDir(), fileName);
        try (OutputStream out = new FileOutputStream(dest)) {
            bmp.compress(Bitmap.CompressFormat.JPEG, 85, out);
        }
        ContentValues values = new ContentValues();
        values.put("nota_id", editingId);
        values.put("file", fileName);
        values.put("creata", System.currentTimeMillis());
        db.getWritableDatabase().insert("immagini", null, values);
        return fileName;
    }

    // ---------------------------------------------------- condividi/esporta

    private String currentNoteText() {
        String title = titleField.getText().toString().trim();
        String body = bodyField.getText().toString().trim();
        if (title.isEmpty()) return body;
        if (body.isEmpty()) return title;
        return title + "\n\n" + body;
    }

    private void shareCurrent() {
        handler.removeCallbacks(autosave);
        saveCurrentNote();
        String text = currentNoteText();
        if (text.isEmpty()) {
            Toast.makeText(this, "La nota è vuota", Toast.LENGTH_SHORT).show();
            return;
        }
        Intent intent = new Intent(Intent.ACTION_SEND);
        intent.setType("text/plain");
        String title = titleField.getText().toString().trim();
        if (!title.isEmpty()) intent.putExtra(Intent.EXTRA_SUBJECT, title);
        intent.putExtra(Intent.EXTRA_TEXT, text);
        startActivity(Intent.createChooser(intent, "Condividi nota"));
    }

    private void exportCurrent(int requestCode) {
        handler.removeCallbacks(autosave);
        saveCurrentNote();
        if (currentNoteText().isEmpty() && editingImages.isEmpty()) {
            Toast.makeText(this, "La nota è vuota", Toast.LENGTH_SHORT).show();
            return;
        }
        String name = titleField.getText().toString().trim();
        if (name.isEmpty()) name = "nota";
        name = name.replaceAll("[\\\\/:*?\"<>|]", "_");
        if (name.length() > 60) name = name.substring(0, 60);
        boolean pdf = requestCode == REQ_EXPORT_PDF;
        Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType(pdf ? "application/pdf" : "text/plain");
        intent.putExtra(Intent.EXTRA_TITLE, name + (pdf ? ".pdf" : ".txt"));
        startActivityForResult(intent, requestCode);
    }

    // ------------------------------------------------------------------ PDF

    private List<String> wrapText(String text, Paint paint, float maxWidth) {
        List<String> lines = new ArrayList<>();
        for (String paragraph : text.split("\n", -1)) {
            if (paragraph.isEmpty()) {
                lines.add("");
                continue;
            }
            String rest = paragraph;
            while (!rest.isEmpty()) {
                int count = paint.breakText(rest, true, maxWidth, null);
                if (count <= 0) count = 1;
                if (count >= rest.length()) {
                    lines.add(rest);
                    break;
                }
                int split = rest.lastIndexOf(' ', count);
                if (split <= 0) split = count;
                lines.add(rest.substring(0, split).trim());
                rest = rest.substring(split).trim();
            }
        }
        return lines;
    }

    private void writePdf(OutputStream out) throws Exception {
        final int pageW = 595;   // A4 in punti
        final int pageH = 842;
        final int margin = 48;
        final float textW = pageW - margin * 2;

        Paint titlePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        titlePaint.setColor(Color.BLACK);
        titlePaint.setTextSize(20);
        titlePaint.setTypeface(Typeface.DEFAULT_BOLD);
        Paint datePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        datePaint.setColor(Color.DKGRAY);
        datePaint.setTextSize(11);
        Paint bodyPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        bodyPaint.setColor(Color.BLACK);
        bodyPaint.setTextSize(12.5f);

        PdfDocument doc = new PdfDocument();
        int pageNumber = 1;
        PdfDocument.Page page = doc.startPage(
                new PdfDocument.PageInfo.Builder(pageW, pageH, pageNumber).create());
        Canvas canvas = page.getCanvas();
        float y = margin;

        String title = titleField.getText().toString().trim();
        if (title.isEmpty()) title = "Nota";
        for (String line : wrapText(title, titlePaint, textW)) {
            if (y > pageH - margin) {
                doc.finishPage(page);
                page = doc.startPage(new PdfDocument.PageInfo.Builder(
                        pageW, pageH, ++pageNumber).create());
                canvas = page.getCanvas();
                y = margin;
            }
            y += 26;
            canvas.drawText(line, margin, y, titlePaint);
        }
        y += 22;
        canvas.drawText(formatDate(editingUpdated), margin, y, datePaint);
        y += 14;

        String body = bodyField.getText().toString();
        if (!body.trim().isEmpty()) {
            for (String line : wrapText(body, bodyPaint, textW)) {
                if (y + 18 > pageH - margin) {
                    doc.finishPage(page);
                    page = doc.startPage(new PdfDocument.PageInfo.Builder(
                            pageW, pageH, ++pageNumber).create());
                    canvas = page.getCanvas();
                    y = margin;
                }
                y += 18;
                if (!line.isEmpty()) {
                    canvas.drawText(line, margin, y, bodyPaint);
                }
            }
        }

        for (String fileName : editingImages) {
            Bitmap bmp = decodeSampled(new File(imagesDir(), fileName), 1200);
            if (bmp == null) continue;
            float scale = Math.min(textW / bmp.getWidth(),
                    (pageH - margin * 2 - 20) / (float) bmp.getHeight());
            if (scale > 1f) scale = 1f;
            float w = bmp.getWidth() * scale;
            float h = bmp.getHeight() * scale;
            if (y + 16 + h > pageH - margin) {
                doc.finishPage(page);
                page = doc.startPage(new PdfDocument.PageInfo.Builder(
                        pageW, pageH, ++pageNumber).create());
                canvas = page.getCanvas();
                y = margin;
            }
            y += 16;
            canvas.drawBitmap(bmp, null,
                    new android.graphics.RectF(margin, y, margin + w, y + h),
                    new Paint(Paint.FILTER_BITMAP_FLAG));
            y += h;
        }

        doc.finishPage(page);
        doc.writeTo(out);
        doc.close();
    }


    // ------------------------------------------------------- backup/ripristina

    private void startBackup() {
        loadNotes();
        if (allNotes.isEmpty()) {
            Toast.makeText(this, "Nessuna nota da salvare nel backup",
                    Toast.LENGTH_SHORT).show();
            return;
        }
        boolean hasProtected = false;
        for (Note n : allNotes) if (n.protetta) hasProtected = true;
        if (!hasProtected) {
            pendingBackupPin = null;
            launchBackupPicker();
            return;
        }
        // Con note protette serve il PIN: senza, il backup non parte
        // (così non rischi un backup senza le note protette).
        EditText field = pinField("PIN");
        TextView error = label("", 14, cDanger, false);
        AlertDialog dialog = dialogBuilder()
                .setTitle("💾 Backup")
                .setView(dialogCol(label(
                        "Hai note protette: inserisci il PIN per "
                                + "includerle nel backup, cifrate. "
                                + "Senza PIN il backup non parte.",
                        15, cText, false), field, error))
                .setNegativeButton("Annulla", (d, w) ->
                        Toast.makeText(this, "Backup annullato",
                                Toast.LENGTH_SHORT).show())
                .setPositiveButton("Continua", null)
                .create();
        dialog.setOnShowListener(d -> dialog
                .getButton(AlertDialog.BUTTON_POSITIVE)
                .setOnClickListener(v -> {
                    String pin = field.getText().toString();
                    if (checkPin(pin)) {
                        pendingBackupPin = pin;
                        dialog.dismiss();
                        launchBackupPicker();
                    } else {
                        error.setText("PIN errato, riprova.");
                        field.setText("");
                    }
                }));
        dialog.show();
        field.requestFocus();
    }

    private void launchBackupPicker() {
        String date = new SimpleDateFormat("yyyy-MM-dd", Locale.ITALIAN)
                .format(new Date());
        Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("application/zip");
        intent.putExtra(Intent.EXTRA_TITLE,
                "blocco-note-backup-" + date + ".zip");
        startActivityForResult(intent, REQ_BACKUP);
    }

    private byte[] readFileBytes(File file) throws Exception {
        try (InputStream in = new FileInputStream(file);
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buf = new byte[8192];
            int r;
            while ((r = in.read(buf)) != -1) out.write(buf, 0, r);
            return out.toByteArray();
        }
    }

    private void writeBackupTo(Uri uri) {
        loadNotes();
        List<BackupCodec.BNote> plain = new ArrayList<>();
        List<BackupCodec.BNote> prot = new ArrayList<>();
        for (Note n : allNotes) {
            BackupCodec.BNote b = new BackupCodec.BNote();
            b.title = n.title;
            b.body = n.body;
            b.created = n.created;
            b.updated = n.updated;
            b.pinned = n.pinned;
            b.color = n.color;
            b.protetta = n.protetta;
            for (String img : n.images) {
                try {
                    b.images.add(readFileBytes(new File(imagesDir(), img)));
                } catch (Exception ignored) {
                    // Immagine mancante: la nota va nel backup senza.
                }
            }
            if (n.protetta) prot.add(b); else plain.add(b);
        }
        String pin = pendingBackupPin;
        pendingBackupPin = null;
        int total = plain.size() + prot.size();
        new Thread(() -> {
            try (OutputStream out =
                         getContentResolver().openOutputStream(uri)) {
                if (out == null) throw new IllegalStateException("stream nullo");
                BackupCodec.writeBackup(out, plain, prot, pin);
                runOnUiThread(() -> Toast.makeText(this,
                        "💾 Backup salvato: " + total
                                + (total == 1 ? " nota" : " note"),
                        Toast.LENGTH_LONG).show());
            } catch (Exception e) {
                runOnUiThread(() -> Toast.makeText(this,
                        "Backup non riuscito", Toast.LENGTH_LONG).show());
            }
        }).start();
    }

    private void startRestore() {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("*/*");
        startActivityForResult(intent, REQ_RESTORE);
    }

    private void readRestoreFrom(Uri uri) {
        new Thread(() -> {
            try (InputStream in = getContentResolver().openInputStream(uri)) {
                if (in == null) throw new IllegalStateException("stream nullo");
                BackupCodec.Parsed parsed = BackupCodec.readBackup(in);
                runOnUiThread(() -> onRestoreParsed(parsed));
            } catch (Exception e) {
                runOnUiThread(() -> dialogBuilder()
                        .setTitle("↩️ Ripristina")
                        .setMessage("Questo file non è un backup valido "
                                + "di Blocco note. Nessuna nota è stata "
                                + "importata.")
                        .setPositiveButton("Ho capito", null)
                        .show());
            }
        }).start();
    }

    private void onRestoreParsed(BackupCodec.Parsed parsed) {
        if (!parsed.hasProtected) {
            importRestored(parsed.plainNotes, new ArrayList<>(), null);
            return;
        }
        EditText field = pinField("PIN del backup");
        TextView error = label("", 14, cDanger, false);
        AlertDialog dialog = dialogBuilder()
                .setTitle("↩️ Ripristina")
                .setView(dialogCol(label(
                        "Il backup contiene note protette: inserisci "
                                + "il PIN con cui è stato creato.",
                        15, cText, false), field, error))
                .setNegativeButton("Annulla", (d, w) ->
                        Toast.makeText(this, "Ripristino annullato",
                                Toast.LENGTH_SHORT).show())
                .setPositiveButton("Ripristina", null)
                .create();
        dialog.setOnShowListener(d -> dialog
                .getButton(AlertDialog.BUTTON_POSITIVE)
                .setOnClickListener(v -> {
                    String pin = field.getText().toString();
                    if (!pin.matches("\\d{4}")) {
                        error.setText("Il PIN deve avere 4 cifre.");
                        return;
                    }
                    new Thread(() -> {
                        try {
                            List<BackupCodec.BNote> prot =
                                    parsed.decryptProtected(pin);
                            runOnUiThread(() -> {
                                dialog.dismiss();
                                onRestoreDecrypted(parsed.plainNotes, prot, pin);
                            });
                        } catch (Exception e) {
                            runOnUiThread(() -> {
                                error.setText("PIN errato, riprova.");
                                field.setText("");
                            });
                        }
                    }).start();
                }));
        dialog.show();
        field.requestFocus();
    }

    private void onRestoreDecrypted(List<BackupCodec.BNote> plain,
                                    List<BackupCodec.BNote> prot,
                                    String backupPin) {
        if (pinIsSet() && !checkPin(backupPin)) {
            // PIN del backup diverso da quello dell'app: le protette
            // non sarebbero apribili, quindi si importano solo le altre.
            dialogBuilder()
                    .setTitle("↩️ Ripristina")
                    .setMessage("Il PIN del backup è diverso da quello "
                            + "di questa app, quindi le note protette "
                            + "non possono essere importate. "
                            + "Importo solo le note non protette?")
                    .setNegativeButton("Annulla", (d, w) ->
                            Toast.makeText(this, "Ripristino annullato",
                                    Toast.LENGTH_SHORT).show())
                    .setPositiveButton("Importa le altre", (d, w) ->
                            importRestored(plain, new ArrayList<>(), null))
                    .show();
            return;
        }
        importRestored(plain, prot, backupPin);
    }

    private void importRestored(List<BackupCodec.BNote> plain,
                                List<BackupCodec.BNote> prot,
                                String backupPin) {
        loadNotes();
        Set<String> existing = new HashSet<>();
        for (Note n : allNotes) {
            existing.add(n.title + "\u0000" + n.body + "\u0000"
                    + n.updated + "\u0000" + n.protetta);
        }
        List<BackupCodec.BNote> all = new ArrayList<>();
        all.addAll(plain);
        all.addAll(prot);
        int pinnedSlots = MAX_PINNED - pinnedCountExcept(-1);
        int imported = 0, skipped = 0, unpinned = 0;
        List<File> writtenFiles = new ArrayList<>();
        SQLiteDatabase d = db.getWritableDatabase();
        d.beginTransaction();
        try {
            for (BackupCodec.BNote b : all) {
                String sig = b.title + "\u0000" + b.body + "\u0000"
                        + b.updated + "\u0000" + b.protetta;
                if (existing.contains(sig)) {
                    skipped++;
                    continue;
                }
                existing.add(sig);
                boolean pinned = b.pinned;
                if (pinned && pinnedSlots <= 0) {
                    pinned = false;
                    unpinned++;
                } else if (pinned) {
                    pinnedSlots--;
                }
                long now = System.currentTimeMillis();
                ContentValues values = new ContentValues();
                values.put("titolo", b.title);
                values.put("testo", b.body);
                values.put("creata", b.created > 0 ? b.created : now);
                values.put("modificata", b.updated > 0 ? b.updated : now);
                values.put("fissata", pinned ? 1 : 0);
                values.put("protetta", b.protetta ? 1 : 0);
                values.put("colore", b.color);
                long noteId = d.insertOrThrow("note", null, values);
                for (byte[] img : b.images) {
                    String fileName = "img_" + System.currentTimeMillis()
                            + "_" + (int) (Math.random() * 1000000) + ".jpg";
                    File dest = new File(imagesDir(), fileName);
                    try (OutputStream out = new FileOutputStream(dest)) {
                        out.write(img);
                    }
                    writtenFiles.add(dest);
                    ContentValues iv = new ContentValues();
                    iv.put("nota_id", noteId);
                    iv.put("file", fileName);
                    iv.put("creata", now);
                    d.insertOrThrow("immagini", null, iv);
                }
                imported++;
            }
            d.setTransactionSuccessful();
        } catch (Exception e) {
            for (File f : writtenFiles) f.delete();
            Toast.makeText(this, "Ripristino non riuscito: "
                    + "nessuna nota è stata importata.",
                    Toast.LENGTH_LONG).show();
            return;
        } finally {
            d.endTransaction();
        }
        // Se l'app non aveva un PIN, adotta quello del backup così
        // le note protette ripristinate si possono aprire.
        if (!prot.isEmpty() && backupPin != null && !pinIsSet()) {
            storePin(backupPin);
        }
        String msg = "↩️ Ripristinate " + imported
                + (imported == 1 ? " nota" : " note");
        if (skipped > 0) {
            msg += " · " + skipped + " già presenti, saltate";
        }
        if (unpinned > 0) {
            msg += " · " + unpinned + " non fissate (massimo 3)";
        }
        Toast.makeText(this, msg, Toast.LENGTH_LONG).show();
        showList();
    }

    // -------------------------------------------------------------- risultati

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (resultCode != RESULT_OK || data == null) {
            if (requestCode == REQ_BACKUP) pendingBackupPin = null;
            return;
        }

        if (requestCode == REQ_PICK_IMAGES) {
            List<Uri> uris = new ArrayList<>();
            ClipData clip = data.getClipData();
            if (clip != null) {
                for (int i = 0; i < clip.getItemCount(); i++) {
                    uris.add(clip.getItemAt(i).getUri());
                }
            } else if (data.getData() != null) {
                uris.add(data.getData());
            }
            int added = 0;
            for (Uri uri : uris) {
                try {
                    editingImages.add(importImage(uri));
                    added++;
                } catch (Exception e) {
                    Toast.makeText(this, "Un'immagine non è stata aggiunta",
                            Toast.LENGTH_LONG).show();
                }
            }
            if (added > 0) {
                refreshImagesRow();
                savedLabel.setText(added == 1
                        ? "Immagine aggiunta · salvata sul telefono"
                        : added + " immagini aggiunte · salvate sul telefono");
            }
            return;
        }

        Uri uri = data.getData();
        if (uri == null) return;
        if (requestCode == REQ_BACKUP) {
            writeBackupTo(uri);
            return;
        }
        if (requestCode == REQ_RESTORE) {
            readRestoreFrom(uri);
            return;
        }
        if (requestCode == REQ_EXPORT_TXT) {
            try (OutputStream out = getContentResolver().openOutputStream(uri)) {
                if (out == null) throw new IllegalStateException("stream nullo");
                out.write(currentNoteText().getBytes(StandardCharsets.UTF_8));
                Toast.makeText(this, "Nota esportata", Toast.LENGTH_SHORT).show();
            } catch (Exception e) {
                Toast.makeText(this, "Esportazione non riuscita",
                        Toast.LENGTH_LONG).show();
            }
        } else if (requestCode == REQ_EXPORT_PDF) {
            try (OutputStream out = getContentResolver().openOutputStream(uri)) {
                if (out == null) throw new IllegalStateException("stream nullo");
                writePdf(out);
                Toast.makeText(this, "PDF esportato", Toast.LENGTH_SHORT).show();
            } catch (Exception e) {
                Toast.makeText(this, "Esportazione PDF non riuscita",
                        Toast.LENGTH_LONG).show();
            }
        }
    }
}
