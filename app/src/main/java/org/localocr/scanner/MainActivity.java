package org.localocr.scanner;

import android.Manifest;
import android.app.Activity;
import android.app.NotificationManager;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.ClipDescription;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.ImageDecoder;
import android.graphics.Matrix;
import android.media.ExifInterface;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PersistableBundle;
import android.os.SystemClock;
import android.provider.MediaStore;
import android.provider.Settings;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.widget.CompoundButton;
import android.widget.EditText;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import com.google.mlkit.vision.common.InputImage;
import com.google.mlkit.vision.text.Text;
import com.google.mlkit.vision.text.TextRecognition;
import com.google.mlkit.vision.text.TextRecognizer;
import com.google.mlkit.vision.text.latin.TextRecognizerOptions;

import java.io.File;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Native UI + Google ML Kit on-device text recognition (Latin script: English, Turkish, …).
 *
 * The app has NO internet permission, so Android itself blocks every connection — the
 * recognition model is bundled in the APK and runs entirely on the phone.
 */
public class MainActivity extends Activity {

    private static final int REQ_PICK = 1;
    private static final int REQ_CAPTURE = 2;
    private static final int REQ_ALERTS = 3;
    private static final int MAX_SIDE = 3200;          // plenty for OCR, keeps memory in check
    private static final int MAX_SHARE_CHARS = 100_000;

    private ImageView preview;
    private View empty, progress;
    private ImageButton rotateBtn;
    private TextView meta, alertMsg;
    private EditText out;
    private Switch alertSwitch;
    private boolean settingSwitch = false;

    private final ExecutorService bg = Executors.newSingleThreadExecutor();
    private final Handler main = new Handler(Looper.getMainLooper());
    private TextRecognizer recognizer;
    private Bitmap current;
    private int rotation = 0;
    private boolean busy = false;
    private int generation = 0; // ignores results from an image that was replaced mid-scan

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        preview = findViewById(R.id.preview);
        empty = findViewById(R.id.empty);
        progress = findViewById(R.id.progress);
        rotateBtn = findViewById(R.id.rotate);
        meta = findViewById(R.id.meta);
        out = findViewById(R.id.out);
        alertMsg = findViewById(R.id.alertMsg);
        alertSwitch = findViewById(R.id.alertSwitch);

        setUpEdgeToEdge();

        findViewById(R.id.camBtn).setOnClickListener(v -> takePhoto());
        findViewById(R.id.galBtn).setOnClickListener(v -> pickImage());
        rotateBtn.setOnClickListener(v -> {
            if (busy || current == null) return;
            rotation = (rotation + 90) % 360;
            recognize();
        });
        findViewById(R.id.copyBtn).setOnClickListener(v -> copyText());
        findViewById(R.id.shareBtn).setOnClickListener(v -> shareText());

        setSwitch(ScreenshotJob.isEnabled(this) && ScreenshotJob.hasMediaPermission(this));
        alertSwitch.setOnCheckedChangeListener((CompoundButton b, boolean on) -> {
            if (!settingSwitch) onAlertsToggled(on);
        });

        handleIncoming(getIntent());
        ScreenshotJob.schedule(this); // re-arm if enabled
    }

    private TextRecognizer recognizer() {
        if (recognizer == null) recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS);
        return recognizer;
    }

    // ---------------------------------------------------------------- edge-to-edge
    @SuppressWarnings("deprecation")
    private void setUpEdgeToEdge() {
        boolean dark = (getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK)
                == Configuration.UI_MODE_NIGHT_YES;
        View root = findViewById(R.id.root);
        final int pl = root.getPaddingLeft(), pt = root.getPaddingTop(),
                pr = root.getPaddingRight(), pb = root.getPaddingBottom();
        if (Build.VERSION.SDK_INT >= 30) {
            getWindow().setDecorFitsSystemWindows(false);
            root.setOnApplyWindowInsetsListener((v, insets) -> {
                android.graphics.Insets i = insets.getInsets(WindowInsets.Type.systemBars()
                        | WindowInsets.Type.displayCutout() | WindowInsets.Type.ime());
                v.setPadding(pl + i.left, pt + i.top, pr + i.right, pb + i.bottom);
                return WindowInsets.CONSUMED;
            });
            WindowInsetsController c = getWindow().getInsetsController();
            if (c != null) {
                int light = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                        | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
                c.setSystemBarsAppearance(dark ? 0 : light, light);
            }
        } else {
            int bgColor = getColor(R.color.app_bg);
            getWindow().setStatusBarColor(bgColor);
            getWindow().setNavigationBarColor(bgColor);
            if (!dark) getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR);
        }
    }

    // ---------------------------------------------------------------- inputs
    private void takePhoto() {
        if (busy) return;
        File f = CaptureProvider.file(this);
        //noinspection ResultOfMethodCallIgnored
        f.delete();
        Uri u = CaptureProvider.uri();
        Intent i = new Intent(MediaStore.ACTION_IMAGE_CAPTURE);
        i.putExtra(MediaStore.EXTRA_OUTPUT, u);
        i.setClipData(ClipData.newRawUri("", u));
        i.addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION | Intent.FLAG_GRANT_READ_URI_PERMISSION);
        try {
            startActivityForResult(i, REQ_CAPTURE);
        } catch (ActivityNotFoundException | SecurityException e) {
            toast("No camera app found — use Gallery instead");
        }
    }

    private void pickImage() {
        if (busy) return;
        Intent i;
        if (Build.VERSION.SDK_INT >= 33) {
            i = new Intent(MediaStore.ACTION_PICK_IMAGES); // system photo picker, no permission
            i.setType("image/*");
        } else {
            i = new Intent(Intent.ACTION_GET_CONTENT);
            i.addCategory(Intent.CATEGORY_OPENABLE);
            i.setType("image/*");
        }
        try {
            startActivityForResult(i, REQ_PICK);
        } catch (ActivityNotFoundException e) {
            Intent fallback = new Intent(Intent.ACTION_GET_CONTENT);
            fallback.addCategory(Intent.CATEGORY_OPENABLE);
            fallback.setType("image/*");
            try { startActivityForResult(fallback, REQ_PICK); } catch (ActivityNotFoundException e2) {
                toast("No photo picker available");
            }
        }
    }

    @Override
    protected void onActivityResult(int code, int result, Intent data) {
        if (code == REQ_PICK) {
            if (result == RESULT_OK && data != null && data.getData() != null) loadImage(data.getData(), null);
            return;
        }
        if (code == REQ_CAPTURE) {
            File f = CaptureProvider.file(this);
            if (result == RESULT_OK && f.exists() && f.length() > 0) loadImage(null, f);
            return;
        }
        super.onActivityResult(code, result, data);
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleIncoming(intent);
    }

    /** Share → OCR Scanner, or a tap on a screenshot notification. */
    @SuppressWarnings("deprecation")
    private void handleIncoming(Intent intent) {
        if (intent == null) return;
        Uri uri = null;
        String action = intent.getAction();
        if (Intent.ACTION_SEND.equals(action)) {
            String type = intent.getType();
            if (type == null || !type.startsWith("image/")) return;
            uri = Build.VERSION.SDK_INT >= 33
                    ? intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri.class)
                    : (Uri) intent.getParcelableExtra(Intent.EXTRA_STREAM);
            if (uri == null && intent.getClipData() != null && intent.getClipData().getItemCount() > 0) {
                uri = intent.getClipData().getItemAt(0).getUri();
            }
        } else if (ScreenshotJob.ACTION_SCAN.equals(action)) {
            uri = intent.getData();
            int id = intent.getIntExtra(ScreenshotJob.EXTRA_NOTIF_ID, 0);
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm != null && id != 0) nm.cancel(id);
        }
        if (uri == null || !"content".equals(uri.getScheme())) return;
        intent.setAction(null); // don't re-scan on recreate
        loadImage(uri, null);
    }

    // ---------------------------------------------------------------- decode + recognize
    private void loadImage(final Uri uri, final File file) {
        final int gen = ++generation;
        busy = true;
        showWorking();
        bg.execute(() -> {
            Bitmap b = null;
            try {
                b = decode(uri, file);
            } catch (Throwable e) {
                // reported below
            }
            final Bitmap decoded = b;
            main.post(() -> {
                if (gen != generation || isDestroyed()) return;
                if (decoded == null) {
                    busy = false;
                    progress.setVisibility(View.GONE);
                    meta.setText("Couldn't open that image");
                    return;
                }
                current = decoded;
                rotation = 0;
                busy = false;
                recognize();
            });
        });
    }

    private Bitmap decode(Uri uri, File file) throws Exception {
        if (Build.VERSION.SDK_INT >= 28) {
            ImageDecoder.Source src = file != null
                    ? ImageDecoder.createSource(file)
                    : ImageDecoder.createSource(getContentResolver(), uri);
            // ImageDecoder applies EXIF rotation automatically.
            return ImageDecoder.decodeBitmap(src, (decoder, info, s) -> {
                int w = info.getSize().getWidth(), h = info.getSize().getHeight();
                int max = Math.max(w, h);
                if (max > MAX_SIDE) {
                    float k = (float) MAX_SIDE / max;
                    decoder.setTargetSize(Math.max(1, Math.round(w * k)), Math.max(1, Math.round(h * k)));
                }
                decoder.setAllocator(ImageDecoder.ALLOCATOR_SOFTWARE);
            });
        }
        // Android 7–8: BitmapFactory + manual EXIF rotation
        BitmapFactory.Options o = new BitmapFactory.Options();
        o.inJustDecodeBounds = true;
        try (InputStream in = open(uri, file)) { BitmapFactory.decodeStream(in, null, o); }
        int sample = 1;
        while (Math.max(o.outWidth, o.outHeight) / sample > MAX_SIDE) sample *= 2;
        BitmapFactory.Options o2 = new BitmapFactory.Options();
        o2.inSampleSize = sample;
        Bitmap b;
        try (InputStream in = open(uri, file)) { b = BitmapFactory.decodeStream(in, null, o2); }
        if (b == null) return null;
        int deg = 0;
        try (InputStream in = open(uri, file)) {
            int ori = new ExifInterface(in).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL);
            if (ori == ExifInterface.ORIENTATION_ROTATE_90) deg = 90;
            else if (ori == ExifInterface.ORIENTATION_ROTATE_180) deg = 180;
            else if (ori == ExifInterface.ORIENTATION_ROTATE_270) deg = 270;
        } catch (Exception ignored) { }
        return deg == 0 ? b : rotate(b, deg);
    }

    private InputStream open(Uri uri, File file) throws Exception {
        return file != null ? new java.io.FileInputStream(file) : getContentResolver().openInputStream(uri);
    }

    private static Bitmap rotate(Bitmap b, int deg) {
        Matrix m = new Matrix();
        m.postRotate(deg);
        return Bitmap.createBitmap(b, 0, 0, b.getWidth(), b.getHeight(), m, true);
    }

    private void recognize() {
        if (current == null) return;
        final int gen = generation;
        final Bitmap img = rotation == 0 ? current : rotate(current, rotation);
        preview.setImageBitmap(img);
        preview.setVisibility(View.VISIBLE);
        empty.setVisibility(View.GONE);
        rotateBtn.setVisibility(View.VISIBLE);
        busy = true;
        showWorking();
        final long t0 = SystemClock.elapsedRealtime();
        recognizer().process(InputImage.fromBitmap(img, 0))
                .addOnSuccessListener(text -> {
                    if (gen != generation) return;
                    showResult(format(text), SystemClock.elapsedRealtime() - t0);
                })
                .addOnFailureListener(e -> {
                    if (gen != generation) return;
                    busy = false;
                    progress.setVisibility(View.GONE);
                    meta.setText("Something went wrong: " + e.getMessage());
                });
    }

    /**
     * Blocks in reading order. Blocks that sit close together (like lines in a screenshot)
     * are joined with a line break; a real gap (a new paragraph or card) gets a blank line.
     */
    private static String format(Text text) {
        StringBuilder sb = new StringBuilder();
        android.graphics.Rect prev = null;
        int prevLineH = 0;
        for (Text.TextBlock block : text.getTextBlocks()) {
            String t = block.getText().trim();
            if (t.isEmpty()) continue;
            android.graphics.Rect box = block.getBoundingBox();
            int lineH = prevLineH;
            if (!block.getLines().isEmpty() && block.getLines().get(0).getBoundingBox() != null) {
                lineH = block.getLines().get(0).getBoundingBox().height();
            }
            if (sb.length() > 0) {
                boolean close = prev != null && box != null && lineH > 0
                        && box.top - prev.bottom < lineH * 0.9;
                sb.append(close ? "\n" : "\n\n");
            }
            sb.append(t);
            prev = box;
            prevLineH = lineH;
        }
        return sb.toString();
    }

    private void showWorking() {
        progress.setVisibility(View.VISIBLE);
        meta.setText("Working…");
    }

    private void showResult(String text, long ms) {
        busy = false;
        progress.setVisibility(View.GONE);
        out.setText(text);
        if (text.isEmpty()) {
            meta.setText("No text found — try a sharper, closer shot");
        } else {
            int words = text.trim().split("\\s+").length;
            meta.setText(words + (words == 1 ? " word" : " words") + " · "
                    + String.format(java.util.Locale.US, "%.1fs", ms / 1000.0));
        }
    }

    // ---------------------------------------------------------------- copy / share
    private void copyText() {
        String text = out.getText().toString();
        if (text.isEmpty()) { toast("Nothing to copy yet"); return; }
        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        ClipData clip = ClipData.newPlainText("OCR text", text);
        // Scanned text can contain personal data: keep it out of the clipboard preview.
        PersistableBundle extras = new PersistableBundle();
        extras.putBoolean(Build.VERSION.SDK_INT >= 33
                ? ClipDescription.EXTRA_IS_SENSITIVE : "android.content.extra.IS_SENSITIVE", true);
        clip.getDescription().setExtras(extras);
        cm.setPrimaryClip(clip);
        if (Build.VERSION.SDK_INT < 33) toast("Copied"); // Android 13+ shows its own confirmation
    }

    private void shareText() {
        String text = out.getText().toString();
        if (text.isEmpty()) { toast("Nothing to share yet"); return; }
        if (text.length() > MAX_SHARE_CHARS) text = text.substring(0, MAX_SHARE_CHARS);
        Intent i = new Intent(Intent.ACTION_SEND);
        i.setType("text/plain");
        i.putExtra(Intent.EXTRA_TEXT, text);
        startActivity(Intent.createChooser(i, "Share text"));
    }

    private void toast(String s) { Toast.makeText(this, s, Toast.LENGTH_SHORT).show(); }

    // ---------------------------------------------------------------- screenshot alerts
    private void setSwitch(boolean on) {
        settingSwitch = true;
        alertSwitch.setChecked(on);
        settingSwitch = false;
    }

    private void onAlertsToggled(boolean on) {
        if (!on) {
            ScreenshotJob.setEnabled(this, false);
            reportAlerts(false, null);
            return;
        }
        List<String> need = missingAlertPermissions();
        if (need.isEmpty()) { finishEnablingAlerts(); return; }
        alertMsg.setText("Asking for permission…");
        requestPermissions(need.toArray(new String[0]), REQ_ALERTS);
    }

    private List<String> missingAlertPermissions() {
        List<String> need = new ArrayList<>();
        if (!ScreenshotJob.hasMediaPermission(this)) {
            if (Build.VERSION.SDK_INT >= 33) {
                need.add(Manifest.permission.READ_MEDIA_IMAGES);
                if (Build.VERSION.SDK_INT >= 34) need.add("android.permission.READ_MEDIA_VISUAL_USER_SELECTED");
            } else {
                need.add(Manifest.permission.READ_EXTERNAL_STORAGE);
            }
        }
        if (!ScreenshotJob.hasNotificationPermission(this)) need.add(Manifest.permission.POST_NOTIFICATIONS);
        return need;
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] perms, int[] results) {
        if (code == REQ_ALERTS) finishEnablingAlerts();
    }

    private void finishEnablingAlerts() {
        boolean media = ScreenshotJob.hasMediaPermission(this);
        boolean notif = ScreenshotJob.hasNotificationPermission(this);
        if (media && notif) {
            ScreenshotJob.setEnabled(this, true);
            reportAlerts(true, null);
            toast("Screenshot alerts on");
            return;
        }
        ScreenshotJob.setEnabled(this, false);
        String msg;
        if (!media && Build.VERSION.SDK_INT >= 34
                && checkSelfPermission("android.permission.READ_MEDIA_VISUAL_USER_SELECTED")
                   == PackageManager.PERMISSION_GRANTED) {
            msg = "Needs \"Allow all\" photo access to see new screenshots.";
        } else if (!media) {
            msg = "Needs photo access to see new screenshots.";
        } else {
            msg = "Needs notification permission.";
        }
        boolean canAskAgain = false;
        for (String p : missingAlertPermissions()) {
            if (shouldShowRequestPermissionRationale(p)) canAskAgain = true;
        }
        reportAlerts(false, canAskAgain ? msg : msg + " Opening Settings…");
        if (!canAskAgain) {
            try {
                startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.fromParts("package", getPackageName(), null)));
            } catch (Exception ignored) { }
        }
    }

    private void reportAlerts(boolean on, String warning) {
        setSwitch(on);
        if (warning != null) {
            alertMsg.setText(warning);
            alertMsg.setTextColor(getColor(R.color.danger));
        } else {
            alertMsg.setText(on ? R.string.alerts_on : R.string.alerts_default);
            alertMsg.setTextColor(getColor(R.color.muted));
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        // Permission may have been revoked in Settings while we were away.
        if (ScreenshotJob.isEnabled(this) && !ScreenshotJob.hasMediaPermission(this)) {
            ScreenshotJob.setEnabled(this, false);
            reportAlerts(false, "Photo access was turned off, so screenshot alerts are off");
        } else if (alertSwitch.isChecked() != ScreenshotJob.isEnabled(this)) {
            reportAlerts(ScreenshotJob.isEnabled(this), null);
        }
    }

    @Override
    protected void onDestroy() {
        generation++;
        bg.shutdownNow();
        if (recognizer != null) recognizer.close();
        super.onDestroy();
    }
}
