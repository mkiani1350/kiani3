package com.example.boilerassistant;

import android.app.Activity;
import android.os.Bundle;
import android.webkit.WebView;
import android.webkit.WebSettings;
import android.webkit.JavascriptInterface;
import android.webkit.WebViewClient;
import android.net.Uri;
import android.content.Intent;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.database.Cursor;
import android.widget.Toast;
import java.io.OutputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import android.database.sqlite.SQLiteOpenHelper;
import android.database.sqlite.SQLiteDatabase;
import org.json.JSONArray;
import org.json.JSONObject;
import org.json.JSONException;

public class MainActivity extends Activity {
  private static final int PICK_BACKUP_FILE = 4107;
  private WebView appWebView;
  private StorageDb storage;

  public class StorageBridge {
    @JavascriptInterface public String load() { return storage.read(); }
    @JavascriptInterface public String seed() { return storage.readSeed(); }
    @JavascriptInterface public boolean save(String json) { return json != null && storage.write(json); }
    @JavascriptInterface public boolean exportBackup(String json) { return json != null && writeBackupFile(json); }
    @JavascriptInterface public void openRestorePicker() { runOnUiThread(() -> openBackupPicker()); }
  }

  private static class StorageDb extends SQLiteOpenHelper {
    private static final int VERSION = 5;
    private final Activity context;
    StorageDb(Activity context) { super(context, "boiler_assistant.db", null, VERSION); this.context = context; }

    @Override public void onConfigure(SQLiteDatabase db) {
      super.onConfigure(db);
      db.setForeignKeyConstraintsEnabled(true);
    }

    private void createTables(SQLiteDatabase db) {
      db.execSQL("CREATE TABLE IF NOT EXISTS brands (id TEXT PRIMARY KEY, name TEXT NOT NULL, payload TEXT NOT NULL)");
      db.execSQL("CREATE TABLE IF NOT EXISTS models (id TEXT PRIMARY KEY, brand_id TEXT NOT NULL, name TEXT NOT NULL, payload TEXT NOT NULL, FOREIGN KEY(brand_id) REFERENCES brands(id) ON DELETE CASCADE)");
      db.execSQL("CREATE INDEX IF NOT EXISTS idx_models_brand ON models(brand_id)");
      db.execSQL("CREATE TABLE IF NOT EXISTS customers (id TEXT PRIMARY KEY, name TEXT NOT NULL, phone TEXT, phone2 TEXT, address TEXT, note TEXT, payload TEXT NOT NULL)");
      db.execSQL("CREATE TABLE IF NOT EXISTS appliances (id TEXT PRIMARY KEY, customer_id TEXT, brand TEXT, model TEXT, serial_number TEXT, payload TEXT NOT NULL, FOREIGN KEY(customer_id) REFERENCES customers(id) ON DELETE SET NULL)");
      db.execSQL("CREATE INDEX IF NOT EXISTS idx_appliances_customer ON appliances(customer_id)");
      db.execSQL("CREATE TABLE IF NOT EXISTS service_jobs (id TEXT PRIMARY KEY, customer_id TEXT, appliance_id TEXT, model TEXT, issue TEXT, result TEXT, status TEXT, labor REAL DEFAULT 0, part_cost REAL DEFAULT 0, service_date TEXT, payload TEXT NOT NULL, FOREIGN KEY(customer_id) REFERENCES customers(id) ON DELETE SET NULL, FOREIGN KEY(appliance_id) REFERENCES appliances(id) ON DELETE SET NULL)");
      db.execSQL("CREATE INDEX IF NOT EXISTS idx_jobs_customer ON service_jobs(customer_id)");
      db.execSQL("CREATE TABLE IF NOT EXISTS parts (id TEXT PRIMARY KEY, name TEXT NOT NULL, quantity REAL DEFAULT 0, unit_price REAL DEFAULT 0, note TEXT, payload TEXT NOT NULL)");
      db.execSQL("CREATE TABLE IF NOT EXISTS job_parts (id TEXT PRIMARY KEY, job_id TEXT NOT NULL, part_id TEXT, part_name TEXT, quantity REAL DEFAULT 0, unit_price REAL DEFAULT 0, payload TEXT NOT NULL, FOREIGN KEY(job_id) REFERENCES service_jobs(id) ON DELETE CASCADE)");
      db.execSQL("CREATE INDEX IF NOT EXISTS idx_job_parts_job ON job_parts(job_id)");
      db.execSQL("CREATE TABLE IF NOT EXISTS fault_codes (id TEXT PRIMARY KEY, brand TEXT, model TEXT, kind TEXT, code TEXT, description TEXT, source TEXT, verification_status TEXT, payload TEXT NOT NULL)");
      db.execSQL("CREATE INDEX IF NOT EXISTS idx_fault_lookup ON fault_codes(brand, model, code)");
      db.execSQL("CREATE TABLE IF NOT EXISTS app_state (id INTEGER PRIMARY KEY CHECK(id=1), payload TEXT NOT NULL, updated_at INTEGER NOT NULL)");
    }

    @Override public void onCreate(SQLiteDatabase db) { createTables(db); }

    @Override public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) {
      createTables(db);
      // v1 stored the complete application state in app_state. Keep it intact;
      // the first successful JS save imports it into the normalized tables.
    }

    private String readLegacy(SQLiteDatabase db) {
      Cursor c = db.rawQuery("SELECT payload FROM app_state WHERE id=1", null);
      try { return c.moveToFirst() ? c.getString(0) : null; } finally { c.close(); }
    }

    synchronized String read() {
      SQLiteDatabase db = getReadableDatabase();
      String saved = readLegacy(db);
      if (saved != null) {
        try { new JSONObject(saved); return saved; } catch (Exception ignored) { }
      }
      return readSeed();
    }

    synchronized String readSeed() {
      try {
        InputStream in = context.getAssets().open("repair_reference_seed.json");
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[4096]; int n;
        while ((n = in.read(buffer)) != -1) out.write(buffer, 0, n);
        in.close();
        return new String(out.toByteArray(), StandardCharsets.UTF_8);
      } catch (Exception ignored) { return ""; }
    }

    private long rowCount(SQLiteDatabase db, String table) {
      Cursor c = db.rawQuery("SELECT COUNT(*) FROM " + table, null);
      try { return c.moveToFirst() ? c.getLong(0) : 0; } finally { c.close(); }
    }

    private JSONArray readPayloads(SQLiteDatabase db, String table) throws JSONException {
      JSONArray arr = new JSONArray();
      Cursor c = db.rawQuery("SELECT payload FROM " + table, null);
      try { while (c.moveToNext()) arr.put(new JSONObject(c.getString(0))); } finally { c.close(); }
      return arr;
    }

    private JSONArray readBrands(SQLiteDatabase db) throws JSONException {
      JSONArray brands = new JSONArray();
      Cursor b = db.rawQuery("SELECT id,name,payload FROM brands ORDER BY name", null);
      try {
        while (b.moveToNext()) {
          JSONObject item = new JSONObject(b.getString(2));
          JSONArray models = new JSONArray();
          Cursor m = db.rawQuery("SELECT name FROM models WHERE brand_id=? ORDER BY name", new String[]{b.getString(0)});
          try { while (m.moveToNext()) models.put(m.getString(0)); } finally { m.close(); }
          item.put("name", b.getString(1)); item.put("models", models); brands.put(item);
        }
      } finally { b.close(); }
      return brands;
    }

    private static String str(JSONObject o, String key) { return o.isNull(key) ? null : o.optString(key, null); }
    private static String id(JSONObject o, String key) { return String.valueOf(o.opt(key) == null ? java.util.UUID.randomUUID().toString() : o.opt(key)); }
    private static ContentValues base(JSONObject o, String id, String tablePayload) {
      ContentValues v = new ContentValues(); v.put("id", id); v.put("payload", tablePayload); return v;
    }

    synchronized boolean write(String json) {
      SQLiteDatabase db = getWritableDatabase();
      try {
        // Keep the complete reference schema intact. Older normalized tables remain
        // for backward compatibility, while app_state is the canonical JSON store.
        new JSONObject(json);
        ContentValues state = new ContentValues();
        state.put("id", 1); state.put("payload", json);
        state.put("updated_at", System.currentTimeMillis());
        db.insertWithOnConflict("app_state", null, state, SQLiteDatabase.CONFLICT_REPLACE);
        return true;
      } catch (Exception e) { return false; }
    }

    private void insertSimple(SQLiteDatabase db, JSONArray a, String table) throws Exception {
      if(a==null)return; for(int i=0;i<a.length();i++){JSONObject o=a.optJSONObject(i);if(o==null)continue;String oid=id(o,"id");ContentValues v=base(o,oid,o.toString());v.put("name",o.optString("name",""));v.put("phone",str(o,"phone"));v.put("phone2",str(o,"phone2"));v.put("address",str(o,"address"));v.put("note",str(o,"note"));db.insertOrThrow(table,null,v);}
    }
    private void insertAppliances(SQLiteDatabase db, JSONArray a) throws Exception {
      if(a==null)return; for(int i=0;i<a.length();i++){JSONObject o=a.optJSONObject(i);if(o==null)continue;ContentValues v=base(o,id(o,"id"),o.toString());v.put("customer_id",str(o,"customerId"));v.put("brand",str(o,"brand"));v.put("model",str(o,"model"));v.put("serial_number",str(o,"serialNumber"));db.insertOrThrow("appliances",null,v);}
    }
    private void insertJobs(SQLiteDatabase db, JSONArray a) throws Exception {
      if(a==null)return; for(int i=0;i<a.length();i++){JSONObject o=a.optJSONObject(i);if(o==null)continue;ContentValues v=base(o,id(o,"id"),o.toString());v.put("customer_id",str(o,"customerId"));v.put("appliance_id",str(o,"applianceId"));v.put("model",str(o,"model"));v.put("issue",str(o,"issue"));v.put("result",str(o,"result"));v.put("status",str(o,"status"));v.put("labor",o.optDouble("labor",0));v.put("part_cost",o.optDouble("cost",o.optDouble("partCost",0)));v.put("service_date",str(o,"date"));db.insertOrThrow("service_jobs",null,v);}
    }
    private void insertJobParts(SQLiteDatabase db, JSONArray a) throws Exception {
      if(a==null)return;
      for(int i=0;i<a.length();i++){
        JSONObject o=a.optJSONObject(i); if(o==null || o.isNull("partId")) continue;
        String jid=id(o,"id"); JSONObject p=new JSONObject();
        p.put("id",jid+":part");p.put("jobId",jid);p.put("partId",o.optString("partId"));
        p.put("partName",o.optString("part",""));p.put("quantity",o.optDouble("partQty",0));p.put("unitPrice",0);
        ContentValues v=new ContentValues();v.put("id",jid+":part");v.put("job_id",jid);
        v.put("part_id",o.optString("partId"));v.put("part_name",o.optString("part",""));
        v.put("quantity",o.optDouble("partQty",0));v.put("unit_price",0);v.put("payload",p.toString());
        db.insertOrThrow("job_parts",null,v);
      }
    }
    private void insertParts(SQLiteDatabase db, JSONArray a) throws Exception {
      if(a==null)return; for(int i=0;i<a.length();i++){JSONObject o=a.optJSONObject(i);if(o==null)continue;ContentValues v=base(o,id(o,"id"),o.toString());v.put("name",o.optString("name",""));v.put("quantity",o.optDouble("qty",o.optDouble("quantity",0)));v.put("unit_price",o.optDouble("price",0));v.put("note",str(o,"note"));db.insertOrThrow("parts",null,v);}
    }
    private void insertFaults(SQLiteDatabase db, JSONArray a) throws Exception {
      if(a==null)return; for(int i=0;i<a.length();i++){JSONObject o=a.optJSONObject(i);if(o==null)continue;ContentValues v=base(o,id(o,"id"),o.toString());v.put("brand",str(o,"brand"));v.put("model",str(o,"model"));v.put("kind",str(o,"kind"));v.put("code",str(o,"code"));v.put("description",str(o,"description"));v.put("source",str(o,"source"));v.put("verification_status",str(o,"status"));db.insertOrThrow("fault_codes",null,v);}
    }
  }

  @Override public void onCreate(Bundle savedInstanceState) {
    super.onCreate(savedInstanceState); storage = new StorageDb(this);
    WebView view = new WebView(this); appWebView = view; WebSettings settings = view.getSettings();
    settings.setJavaScriptEnabled(true); settings.setDomStorageEnabled(true); settings.setAllowFileAccess(true); settings.setAllowContentAccess(false);
    settings.setAllowFileAccessFromFileURLs(false); settings.setAllowUniversalAccessFromFileURLs(false);
    settings.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
    view.setWebViewClient(new WebViewClient() {
      @Override public boolean shouldOverrideUrlLoading(WebView webView, String url) {
        return url == null || !url.equals("file:///android_asset/index.html");
      }
      @Override public boolean shouldOverrideUrlLoading(WebView webView, android.webkit.WebResourceRequest request) {
        Uri uri = request == null ? null : request.getUrl();
        return uri == null || !"file".equals(uri.getScheme()) || !"/android_asset/index.html".equals(uri.getPath());
      }
    });
    view.addJavascriptInterface(new StorageBridge(), "AndroidStorage"); view.setBackgroundColor(0xFFF2F5F8); setContentView(view);
    view.loadUrl("file:///android_asset/index.html");
  }
  private boolean writeBackupFile(String json) {
    try {
      String filename = "boiler-repair-backup-" + new java.text.SimpleDateFormat("yyyyMMdd-HHmm", java.util.Locale.US).format(new java.util.Date()) + ".json";
      if (Build.VERSION.SDK_INT >= 29) {
        ContentValues values = new ContentValues(); values.put(MediaStore.MediaColumns.DISPLAY_NAME, filename);
        values.put(MediaStore.MediaColumns.MIME_TYPE, "application/json"); values.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS);
        Uri uri = getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
        if (uri == null) return false;
        try (OutputStream out = getContentResolver().openOutputStream(uri)) { if (out == null) return false; out.write(json.getBytes(StandardCharsets.UTF_8)); out.flush(); }
      } else {
        java.io.File dir = getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS); if (dir == null) return false;
        java.io.File file = new java.io.File(dir, filename);
        try (java.io.FileOutputStream out = new java.io.FileOutputStream(file)) { out.write(json.getBytes(StandardCharsets.UTF_8)); out.flush(); }
      }
      runOnUiThread(() -> Toast.makeText(this, "فایل پشتیبان در پوشه Downloads ذخیره شد.", Toast.LENGTH_LONG).show()); return true;
    } catch (Exception e) { runOnUiThread(() -> Toast.makeText(this, "ذخیره پشتیبان ناموفق بود.", Toast.LENGTH_LONG).show()); return false; }
  }
  private void openBackupPicker() {
    try { Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT); intent.addCategory(Intent.CATEGORY_OPENABLE); intent.setType("application/json"); startActivityForResult(intent, PICK_BACKUP_FILE); }
    catch (Exception e) { Toast.makeText(this, "بازکردن انتخاب‌گر فایل ممکن نیست.", Toast.LENGTH_LONG).show(); }
  }
  @Override protected void onActivityResult(int requestCode, int resultCode, Intent data) {
    super.onActivityResult(requestCode, resultCode, data);
    if (requestCode == PICK_BACKUP_FILE && resultCode == RESULT_OK && data != null && data.getData() != null) {
      try (InputStream in = getContentResolver().openInputStream(data.getData()); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
        if (in == null) throw new java.io.IOException("No input stream"); byte[] buf = new byte[8192]; int n; while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
        String json = new String(out.toByteArray(), StandardCharsets.UTF_8);
        if (appWebView != null) appWebView.evaluateJavascript("window.onNativeRestore(" + JSONObject.quote(json) + ")", null);
      } catch (Exception e) { Toast.makeText(this, "خواندن فایل پشتیبان ناموفق بود.", Toast.LENGTH_LONG).show(); }
    }
  }
  @Override public void onDestroy() { if (storage != null) storage.close(); super.onDestroy(); }
}
