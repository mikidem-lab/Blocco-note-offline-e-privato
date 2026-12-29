package it.michele.blocconote;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

import javax.crypto.Cipher;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.PBEKeySpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Formato di backup (versione 1): file ZIP con
 * - manifest.json: note non protette in chiaro + sezione protetta cifrata
 * - immagini/<n>_<m>.jpg: immagini delle note non protette
 * - protette/<n>.bin: immagini delle note protette, cifrate
 *
 * Le note protette (titolo, testo, date, colore, fissata e riferimenti
 * alle immagini) stanno in un JSON cifrato con AES-GCM; la chiave è
 * derivata dal PIN con PBKDF2-HMAC-SHA256 e salt casuale. Senza il PIN
 * giusto il contenuto protetto non è leggibile.
 *
 * Classe Java pura (niente Android): testabile su JVM.
 */
public final class BackupCodec {

    public static final String FORMAT = "blocco-note-backup";
    public static final int VERSION = 1;
    private static final int PBKDF2_ITERATIONS = 120000;
    private static final long MAX_MANIFEST = 10L * 1024 * 1024;
    private static final long MAX_ENTRY = 32L * 1024 * 1024;
    private static final long MAX_TOTAL = 256L * 1024 * 1024;
    private static final int MAX_ENTRIES = 5000;

    private BackupCodec() {}

    public static class BNote {
        public String title = "";
        public String body = "";
        public long created;
        public long updated;
        public boolean pinned;
        public int color;
        public boolean protetta;
        public List<byte[]> images = new ArrayList<>();
        // Solo durante la lettura del manifest.
        transient List<String> imageRefs;
    }

    public static class Parsed {
        public List<BNote> plainNotes = new ArrayList<>();
        public boolean hasProtected;
        // Dati cifrati in attesa del PIN.
        private byte[] salt;
        private byte[] iv;
        private byte[] cipherText;
        private Map<String, byte[]> encryptedImages = new HashMap<>();

        /** Decifra le note protette. Lancia eccezione se il PIN è errato. */
        public List<BNote> decryptProtected(String pin) throws Exception {
            if (!hasProtected) return new ArrayList<>();
            SecretKeySpec key = deriveKey(pin, salt);
            byte[] json = aesGcmDecrypt(key, iv, cipherText);
            Object root = Json.parse(new String(json, StandardCharsets.UTF_8));
            List<BNote> notes = notesFromJson(root, true);
            for (BNote n : notes) {
                List<byte[]> imgs = new ArrayList<>();
                for (String ref : n.imageRefs) {
                    byte[] blob = encryptedImages.get(ref);
                    if (blob == null || blob.length <= 12) {
                        throw new IOException("Immagine protetta mancante nel backup");
                    }
                    byte[] imgIv = Arrays.copyOfRange(blob, 0, 12);
                    byte[] imgCt = Arrays.copyOfRange(blob, 12, blob.length);
                    imgs.add(aesGcmDecrypt(key, imgIv, imgCt));
                }
                n.images = imgs;
                n.imageRefs = null;
            }
            return notes;
        }
    }

    // ------------------------------------------------------------ scrittura

    public static void writeBackup(OutputStream out, List<BNote> plainNotes,
                                   List<BNote> protectedNotes, String pin)
            throws Exception {
        SecureRandom random = new SecureRandom();
        Map<String, Object> manifest = new LinkedHashMap<>();
        manifest.put("format", FORMAT);
        manifest.put("version", (long) VERSION);
        manifest.put("created", System.currentTimeMillis());

        List<Object> plainJson = new ArrayList<>();
        List<String[]> plainImageEntries = new ArrayList<>(); // nome, indice nota, indice img
        for (int i = 0; i < plainNotes.size(); i++) {
            BNote n = plainNotes.get(i);
            List<Object> refs = new ArrayList<>();
            for (int j = 0; j < n.images.size(); j++) {
                String name = "immagini/" + i + "_" + j + ".jpg";
                refs.add(name);
                plainImageEntries.add(new String[]{name,
                        String.valueOf(i), String.valueOf(j)});
            }
            plainJson.add(noteToJson(n, refs));
        }
        manifest.put("notes", plainJson);

        List<String[]> protectedImageEntries = new ArrayList<>();
        List<byte[]> protectedImageBlobs = new ArrayList<>();
        if (protectedNotes != null && !protectedNotes.isEmpty()) {
            if (pin == null || pin.isEmpty()) {
                throw new IllegalArgumentException(
                        "PIN necessario per le note protette");
            }
            byte[] salt = new byte[16];
            random.nextBytes(salt);
            SecretKeySpec key = deriveKey(pin, salt);

            List<Object> protJson = new ArrayList<>();
            int counter = 0;
            for (BNote n : protectedNotes) {
                List<Object> refs = new ArrayList<>();
                for (byte[] img : n.images) {
                    String name = "protette/" + (counter++) + ".bin";
                    byte[] imgIv = new byte[12];
                    random.nextBytes(imgIv);
                    byte[] ct = aesGcmEncrypt(key, imgIv, img);
                    byte[] blob = new byte[12 + ct.length];
                    System.arraycopy(imgIv, 0, blob, 0, 12);
                    System.arraycopy(ct, 0, blob, 12, ct.length);
                    refs.add(name);
                    protectedImageEntries.add(new String[]{name});
                    protectedImageBlobs.add(blob);
                }
                protJson.add(noteToJson(n, refs));
            }
            Map<String, Object> protRoot = new LinkedHashMap<>();
            protRoot.put("notes", protJson);
            byte[] iv = new byte[12];
            random.nextBytes(iv);
            byte[] ct = aesGcmEncrypt(key, iv,
                    Json.write(protRoot).getBytes(StandardCharsets.UTF_8));

            Map<String, Object> prot = new LinkedHashMap<>();
            prot.put("kdf", "PBKDF2WithHmacSHA256");
            prot.put("iterations", (long) PBKDF2_ITERATIONS);
            prot.put("salt", Base64.getEncoder().encodeToString(salt));
            prot.put("iv", Base64.getEncoder().encodeToString(iv));
            prot.put("data", Base64.getEncoder().encodeToString(ct));
            manifest.put("protected", prot);
        } else {
            manifest.put("protected", null);
        }

        ZipOutputStream zip = new ZipOutputStream(out);
        zip.putNextEntry(new ZipEntry("manifest.json"));
        zip.write(Json.write(manifest).getBytes(StandardCharsets.UTF_8));
        zip.closeEntry();
        for (String[] e : plainImageEntries) {
            zip.putNextEntry(new ZipEntry(e[0]));
            zip.write(plainNotes.get(Integer.parseInt(e[1]))
                    .images.get(Integer.parseInt(e[2])));
            zip.closeEntry();
        }
        for (int i = 0; i < protectedImageEntries.size(); i++) {
            zip.putNextEntry(new ZipEntry(protectedImageEntries.get(i)[0]));
            zip.write(protectedImageBlobs.get(i));
            zip.closeEntry();
        }
        zip.finish();
        zip.flush();
    }

    private static Map<String, Object> noteToJson(BNote n, List<Object> refs) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("title", n.title == null ? "" : n.title);
        m.put("body", n.body == null ? "" : n.body);
        m.put("created", n.created);
        m.put("updated", n.updated);
        m.put("pinned", n.pinned);
        m.put("color", (long) n.color);
        m.put("images", refs);
        return m;
    }

    // -------------------------------------------------------------- lettura

    public static Parsed readBackup(InputStream in) throws Exception {
        Map<String, byte[]> entries = new HashMap<>();
        long total = 0;
        int count = 0;
        ZipInputStream zip = new ZipInputStream(in);
        ZipEntry entry;
        while ((entry = zip.getNextEntry()) != null) {
            if (++count > MAX_ENTRIES) {
                throw new IOException("Troppi file nel backup");
            }
            String name = entry.getName();
            if (!name.equals("manifest.json")
                    && !name.matches("immagini/\\d+_\\d+\\.jpg")
                    && !name.matches("protette/\\d+\\.bin")) {
                throw new IOException("File inatteso nel backup: " + name);
            }
            byte[] data = readLimited(zip,
                    name.equals("manifest.json") ? MAX_MANIFEST : MAX_ENTRY);
            total += data.length;
            if (total > MAX_TOTAL) {
                throw new IOException("Backup troppo grande");
            }
            entries.put(name, data);
        }
        byte[] manifestBytes = entries.get("manifest.json");
        if (manifestBytes == null) {
            throw new IOException("Non è un backup di Blocco note");
        }
        Object rootObj = Json.parse(
                new String(manifestBytes, StandardCharsets.UTF_8));
        Map<String, Object> root = asObject(rootObj);
        if (!FORMAT.equals(root.get("format"))) {
            throw new IOException("Non è un backup di Blocco note");
        }
        long version = asLong(root.get("version"), -1);
        if (version < 1 || version > VERSION) {
            throw new IOException("Versione di backup non supportata");
        }

        Parsed parsed = new Parsed();
        parsed.plainNotes = notesFromJson(root, false);
        for (BNote n : parsed.plainNotes) {
            List<byte[]> imgs = new ArrayList<>();
            for (String ref : n.imageRefs) {
                byte[] data = entries.get(ref);
                if (data == null) {
                    throw new IOException("Immagine mancante nel backup");
                }
                imgs.add(data);
            }
            n.images = imgs;
            n.imageRefs = null;
        }

        Object protObj = root.get("protected");
        if (protObj != null) {
            Map<String, Object> prot = asObject(protObj);
            parsed.hasProtected = true;
            parsed.salt = Base64.getDecoder().decode(asString(prot.get("salt")));
            parsed.iv = Base64.getDecoder().decode(asString(prot.get("iv")));
            parsed.cipherText =
                    Base64.getDecoder().decode(asString(prot.get("data")));
            for (Map.Entry<String, byte[]> e : entries.entrySet()) {
                if (e.getKey().startsWith("protette/")) {
                    parsed.encryptedImages.put(e.getKey(), e.getValue());
                }
            }
        }
        return parsed;
    }

    private static byte[] readLimited(InputStream in, long max)
            throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int r;
        while ((r = in.read(buf)) != -1) {
            if (out.size() + r > max) {
                throw new IOException("File troppo grande nel backup");
            }
            out.write(buf, 0, r);
        }
        return out.toByteArray();
    }

    @SuppressWarnings("unchecked")
    private static List<BNote> notesFromJson(Object root, boolean protetta)
            throws IOException {
        Map<String, Object> map = asObject(root);
        Object notesObj = map.get("notes");
        List<BNote> result = new ArrayList<>();
        if (notesObj == null) return result;
        if (!(notesObj instanceof List)) {
            throw new IOException("Backup non valido");
        }
        for (Object item : (List<Object>) notesObj) {
            Map<String, Object> m = asObject(item);
            BNote n = new BNote();
            n.title = asString(m.get("title"));
            n.body = asString(m.get("body"));
            n.created = asLong(m.get("created"), 0);
            n.updated = asLong(m.get("updated"), n.created);
            n.pinned = Boolean.TRUE.equals(m.get("pinned"));
            n.color = (int) asLong(m.get("color"), 0);
            n.protetta = protetta;
            n.imageRefs = new ArrayList<>();
            Object imgs = m.get("images");
            if (imgs instanceof List) {
                for (Object ref : (List<Object>) imgs) {
                    n.imageRefs.add(asString(ref));
                }
            }
            result.add(n);
        }
        return result;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asObject(Object o) throws IOException {
        if (!(o instanceof Map)) throw new IOException("Backup non valido");
        return (Map<String, Object>) o;
    }

    private static String asString(Object o) {
        return o instanceof String ? (String) o : "";
    }

    private static long asLong(Object o, long fallback) {
        return o instanceof Number ? ((Number) o).longValue() : fallback;
    }

    // --------------------------------------------------------------- crypto

    private static SecretKeySpec deriveKey(String pin, byte[] salt)
            throws Exception {
        PBEKeySpec spec = new PBEKeySpec(pin.toCharArray(), salt,
                PBKDF2_ITERATIONS, 256);
        byte[] key = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
                .generateSecret(spec).getEncoded();
        return new SecretKeySpec(key, "AES");
    }

    private static byte[] aesGcmEncrypt(SecretKeySpec key, byte[] iv,
                                        byte[] plain) throws Exception {
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(128, iv));
        return cipher.doFinal(plain);
    }

    private static byte[] aesGcmDecrypt(SecretKeySpec key, byte[] iv,
                                        byte[] cipherText) throws Exception {
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(128, iv));
        return cipher.doFinal(cipherText);
    }

    // ----------------------------------------------------------------- JSON
    // JSON minimale ma completo per i tipi usati nel manifest:
    // oggetti, array, stringhe, numeri interi, booleani, null.

    static final class Json {
        private Json() {}

        static String write(Object value) {
            StringBuilder sb = new StringBuilder();
            writeValue(sb, value);
            return sb.toString();
        }

        private static void writeValue(StringBuilder sb, Object v) {
            if (v == null) {
                sb.append("null");
            } else if (v instanceof String) {
                writeString(sb, (String) v);
            } else if (v instanceof Boolean || v instanceof Number) {
                sb.append(v.toString());
            } else if (v instanceof Map) {
                sb.append('{');
                boolean first = true;
                for (Map.Entry<?, ?> e : ((Map<?, ?>) v).entrySet()) {
                    if (!first) sb.append(',');
                    first = false;
                    writeString(sb, String.valueOf(e.getKey()));
                    sb.append(':');
                    writeValue(sb, e.getValue());
                }
                sb.append('}');
            } else if (v instanceof List) {
                sb.append('[');
                boolean first = true;
                for (Object item : (List<?>) v) {
                    if (!first) sb.append(',');
                    first = false;
                    writeValue(sb, item);
                }
                sb.append(']');
            } else {
                throw new IllegalArgumentException("Tipo JSON non supportato");
            }
        }

        private static void writeString(StringBuilder sb, String s) {
            sb.append('"');
            for (int i = 0; i < s.length(); i++) {
                char c = s.charAt(i);
                switch (c) {
                    case '"': sb.append("\\\""); break;
                    case '\\': sb.append("\\\\"); break;
                    case '\n': sb.append("\\n"); break;
                    case '\r': sb.append("\\r"); break;
                    case '\t': sb.append("\\t"); break;
                    case '\b': sb.append("\\b"); break;
                    case '\f': sb.append("\\f"); break;
                    default:
                        if (c < 0x20) {
                            sb.append(String.format("\\u%04x", (int) c));
                        } else {
                            sb.append(c);
                        }
                }
            }
            sb.append('"');
        }

        static Object parse(String text) throws IOException {
            Parser p = new Parser(text);
            Object v = p.value();
            p.ws();
            if (!p.atEnd()) throw new IOException("JSON non valido");
            return v;
        }

        private static final class Parser {
            private final String s;
            private int i;

            Parser(String s) { this.s = s; }

            boolean atEnd() { return i >= s.length(); }

            void ws() {
                while (i < s.length() && " \t\n\r".indexOf(s.charAt(i)) >= 0) i++;
            }

            private char peek() throws IOException {
                ws();
                if (atEnd()) throw new IOException("JSON incompleto");
                return s.charAt(i);
            }

            Object value() throws IOException {
                char c = peek();
                if (c == '{') return object();
                if (c == '[') return array();
                if (c == '"') return string();
                if (c == 't') { expect("true"); return Boolean.TRUE; }
                if (c == 'f') { expect("false"); return Boolean.FALSE; }
                if (c == 'n') { expect("null"); return null; }
                return number();
            }

            private void expect(String literal) throws IOException {
                if (!s.startsWith(literal, i)) {
                    throw new IOException("JSON non valido");
                }
                i += literal.length();
            }

            private Map<String, Object> object() throws IOException {
                Map<String, Object> map = new LinkedHashMap<>();
                i++; // {
                if (peek() == '}') { i++; return map; }
                while (true) {
                    String key = string();
                    if (peek() != ':') throw new IOException("JSON non valido");
                    i++;
                    map.put(key, value());
                    char c = peek();
                    if (c == ',') { i++; continue; }
                    if (c == '}') { i++; return map; }
                    throw new IOException("JSON non valido");
                }
            }

            private List<Object> array() throws IOException {
                List<Object> list = new ArrayList<>();
                i++; // [
                if (peek() == ']') { i++; return list; }
                while (true) {
                    list.add(value());
                    char c = peek();
                    if (c == ',') { i++; continue; }
                    if (c == ']') { i++; return list; }
                    throw new IOException("JSON non valido");
                }
            }

            private String string() throws IOException {
                if (peek() != '"') throw new IOException("JSON non valido");
                i++;
                StringBuilder sb = new StringBuilder();
                while (true) {
                    if (atEnd()) throw new IOException("JSON incompleto");
                    char c = s.charAt(i++);
                    if (c == '"') return sb.toString();
                    if (c != '\\') { sb.append(c); continue; }
                    if (atEnd()) throw new IOException("JSON incompleto");
                    char e = s.charAt(i++);
                    switch (e) {
                        case '"': sb.append('"'); break;
                        case '\\': sb.append('\\'); break;
                        case '/': sb.append('/'); break;
                        case 'b': sb.append('\b'); break;
                        case 'f': sb.append('\f'); break;
                        case 'n': sb.append('\n'); break;
                        case 'r': sb.append('\r'); break;
                        case 't': sb.append('\t'); break;
                        case 'u':
                            if (i + 4 > s.length()) {
                                throw new IOException("JSON non valido");
                            }
                            sb.append((char) Integer.parseInt(
                                    s.substring(i, i + 4), 16));
                            i += 4;
                            break;
                        default:
                            throw new IOException("JSON non valido");
                    }
                }
            }

            private Number number() throws IOException {
                int start = i;
                while (i < s.length()
                        && "-+0123456789.eE".indexOf(s.charAt(i)) >= 0) i++;
                if (start == i) throw new IOException("JSON non valido");
                String num = s.substring(start, i);
                try {
                    if (num.indexOf('.') >= 0 || num.indexOf('e') >= 0
                            || num.indexOf('E') >= 0) {
                        return Double.parseDouble(num);
                    }
                    return Long.parseLong(num);
                } catch (NumberFormatException ex) {
                    throw new IOException("JSON non valido");
                }
            }
        }
    }
}
