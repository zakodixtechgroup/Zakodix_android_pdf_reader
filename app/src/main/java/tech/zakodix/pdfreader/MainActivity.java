package tech.zakodix.pdfreader;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.UriPermission;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.OpenableColumns;
import android.view.LayoutInflater;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.widget.ImageButton;
import android.widget.TextView;
import android.widget.Toast;

public class MainActivity extends Activity implements PdfView.Listener {

    private static final int REQUEST_OPEN = 1001;
    private static final String PREFS = "pdf_viewer";
    private static final String KEY_LAST_URI = "last_uri";
    private static final String KEY_LAST_NAME = "last_name";

    private View root;
    private PdfView pdfView;
    private View topBar;
    private View emptyState;
    private View recentCard;
    private View loadingOverlay;
    private TextView pagePill;
    private TextView titleView;
    private TextView emptySubtitle;
    private TextView recentName;
    private ImageButton backButton;
    private ImageButton openTopButton;
    private ImageButton aboutButton;
    private View aboutFooter;
    private SharedPreferences prefs;

    private String currentName = "";
    private Uri currentUri;
    private boolean hasDocument = false;
    private boolean opening = false;
    private boolean chromeVisible = true;
    private boolean openAttemptFromRecent = false;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        prefs = getSharedPreferences(PREFS, MODE_PRIVATE);

        root = findViewById(R.id.root);
        pdfView = findViewById(R.id.pdfView);
        topBar = findViewById(R.id.topBar);
        emptyState = findViewById(R.id.emptyState);
        recentCard = findViewById(R.id.recentCard);
        loadingOverlay = findViewById(R.id.loadingOverlay);
        pagePill = findViewById(R.id.pagePill);
        titleView = findViewById(R.id.titleView);
        emptySubtitle = findViewById(R.id.emptySubtitle);
        recentName = findViewById(R.id.recentName);
        backButton = findViewById(R.id.backButton);
        openTopButton = findViewById(R.id.openTopButton);
        aboutButton = findViewById(R.id.aboutButton);
        aboutFooter = findViewById(R.id.aboutFooter);
        TextView openButton = findViewById(R.id.openButton);

        applyWindowInsets();
        forceLightSystemBarIcons();

        backButton.setOnClickListener(v -> finish());
        openTopButton.setOnClickListener(v -> launchPicker());
        aboutButton.setOnClickListener(v -> showAboutDialog());
        aboutFooter.setOnClickListener(v -> showAboutDialog());
        openButton.setOnClickListener(v -> launchPicker());
        recentCard.setOnClickListener(v -> {
            Uri recent = getRecentUri();
            if (recent != null) {
                openUri(recent, getRecentName(), true);
            }
        });

        pdfView.setListener(this);
        handleIntent(getIntent());
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleIntent(intent);
    }

    @Override
    protected void onDestroy() {
        if (pdfView != null) pdfView.shutdown();
        super.onDestroy();
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        if (root != null) root.requestApplyInsets();
    }

    private void applyWindowInsets() {
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            int left, top, right, bottom;
            if (Build.VERSION.SDK_INT >= 30) {
                android.graphics.Insets bars = insets.getInsets(
                        WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                left = bars.left;
                top = bars.top;
                right = bars.right;
                bottom = bars.bottom;
            } else {
                left = insets.getSystemWindowInsetLeft();
                top = insets.getSystemWindowInsetTop();
                right = insets.getSystemWindowInsetRight();
                bottom = insets.getSystemWindowInsetBottom();
            }
            v.setPadding(left, top, right, bottom);
            return insets;
        });
        root.requestApplyInsets();
    }

    @SuppressWarnings("deprecation")
    private void forceLightSystemBarIcons() {
        if (Build.VERSION.SDK_INT >= 30) {
            WindowInsetsController controller = getWindow().getInsetsController();
            if (controller != null) {
                controller.setSystemBarsAppearance(0,
                        WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                                | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS);
            }
        } else {
            View decor = getWindow().getDecorView();
            decor.setSystemUiVisibility(decor.getSystemUiVisibility()
                    & ~View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
                    & ~View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR);
        }
    }

    // ---------------------------------------------------------------------
    // Intents / file selection
    // ---------------------------------------------------------------------

    private void handleIntent(Intent intent) {
        Uri uri = null;
        if (intent != null) {
            String action = intent.getAction();
            if (Intent.ACTION_VIEW.equals(action)) {
                uri = intent.getData();
                if (uri == null) uri = firstClipUri(intent);
            } else if (Intent.ACTION_SEND.equals(action)) {
                uri = sendUri(intent);
            }
        }

        if (uri != null) {
            if (!isSupportedUri(uri)) {
                // Do not display an error that could be used to probe intent handling; just ignore.
                if (!hasDocument && !opening) showEmpty(null);
                return;
            }
            openUri(uri, resolveDisplayName(uri), false);
        } else if (!hasDocument && !opening) {
            showEmpty(null);
        }
    }

    /**
     * Only local document URIs are accepted. Network schemes (http/https), android.resource and
     * anything else coming from an explicit intent are rejected before touching the file system.
     */
    private static boolean isSupportedUri(Uri uri) {
        if (uri == null) return false;
        String scheme = uri.getScheme();
        return "content".equalsIgnoreCase(scheme) || "file".equalsIgnoreCase(scheme);
    }

    private static Uri firstClipUri(Intent intent) {
        ClipData clip = intent.getClipData();
        if (clip != null && clip.getItemCount() > 0) {
            return clip.getItemAt(0).getUri();
        }
        return null;
    }

    private static Uri sendUri(Intent intent) {
        if (Build.VERSION.SDK_INT >= 33) {
            Uri uri = intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri.class);
            if (uri != null) return uri;
        } else {
            //noinspection deprecation
            Uri uri = intent.getParcelableExtra(Intent.EXTRA_STREAM);
            if (uri != null) return uri;
        }
        Uri clip = firstClipUri(intent);
        return clip != null ? clip : intent.getData();
    }

    private void launchPicker() {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("application/pdf");
        try {
            startActivityForResult(intent, REQUEST_OPEN);
        } catch (ActivityNotFoundException e) {
            Intent fallback = new Intent(Intent.ACTION_GET_CONTENT);
            fallback.addCategory(Intent.CATEGORY_OPENABLE);
            fallback.setType("application/pdf");
            try {
                startActivityForResult(Intent.createChooser(fallback, getString(R.string.choose_pdf)), REQUEST_OPEN);
            } catch (ActivityNotFoundException ignored) {
                // No document picker available.
            }
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQUEST_OPEN && resultCode == RESULT_OK && data != null) {
            Uri uri = data.getData();
            if (uri == null) return;
            try {
                getContentResolver().takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
            } catch (SecurityException | IllegalArgumentException ignored) {
                // Not all providers grant persistable permissions.
            }
            openUri(uri, resolveDisplayName(uri), false);
        }
    }

    private String resolveDisplayName(Uri uri) {
        String name = null;
        try {
            if ("content".equals(uri.getScheme())) {
                try (Cursor cursor = getContentResolver().query(
                        uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
                    if (cursor != null && cursor.moveToFirst()) {
                        int index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                        if (index >= 0) name = cursor.getString(index);
                    }
                }
            } else if ("file".equals(uri.getScheme())) {
                name = uri.getLastPathSegment();
            }
        } catch (RuntimeException ignored) {
            // Fall back to the URI below.
        }
        if (name == null || name.trim().isEmpty()) {
            String last = uri.getLastPathSegment();
            name = (last != null && !last.isEmpty()) ? last : "PDF";
        }
        return name;
    }

    private void openUri(Uri uri, String name, boolean fromRecent) {
        if (!isSupportedUri(uri)) return;
        currentUri = uri;
        currentName = (name != null && !name.trim().isEmpty()) ? name : "PDF";
        openAttemptFromRecent = fromRecent;
        hasDocument = false;
        opening = true;
        chromeVisible = true;
        try {
            if ("content".equals(uri.getScheme())) {
                getContentResolver().takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
            }
        } catch (SecurityException | IllegalArgumentException ignored) {
            // Temporary URI grants cannot always be persisted.
        }
        titleView.setText(currentName);
        showLoading();
        pdfView.open(uri);
    }

    // ---------------------------------------------------------------------
    // UI state
    // ---------------------------------------------------------------------

    private void showLoading() {
        emptyState.setVisibility(View.GONE);
        topBar.setVisibility(View.GONE);
        pagePill.setVisibility(View.GONE);
        recentCard.setVisibility(View.GONE);
        loadingOverlay.setVisibility(View.VISIBLE);
    }

    private void showEmpty(String errorMessage) {
        opening = false;
        hasDocument = false;
        chromeVisible = true;
        loadingOverlay.setVisibility(View.GONE);
        topBar.setVisibility(View.GONE);
        pagePill.setVisibility(View.GONE);
        emptyState.setVisibility(View.VISIBLE);
        if (errorMessage != null) {
            emptySubtitle.setText(errorMessage);
        } else {
            emptySubtitle.setText(R.string.empty_subtitle);
        }

        Uri recentUri = getRecentUri();
        String recent = getRecentName();
        if (errorMessage == null && recentUri != null && recent != null) {
            recentName.setText(recent);
            recentCard.setVisibility(View.VISIBLE);
        } else {
            recentCard.setVisibility(View.GONE);
        }
    }

    private Uri getRecentUri() {
        String value = prefs.getString(KEY_LAST_URI, null);
        if (value == null || value.isEmpty()) return null;
        try {
            return Uri.parse(value);
        } catch (RuntimeException e) {
            return null;
        }
    }

    private String getRecentName() {
        String value = prefs.getString(KEY_LAST_NAME, null);
        return (value == null || value.isEmpty()) ? null : value;
    }

    /**
     * A recent entry is only useful if we can reopen it later. Temporary grants from other apps
     * (and content URIs that were not persisted) are not saved as "recent".
     */
    private boolean isUriPersistable(Uri uri) {
        if ("file".equals(uri.getScheme())) return true;
        try {
            for (UriPermission permission : getContentResolver().getPersistedUriPermissions()) {
                if (permission.isReadPermission() && permission.getUri().equals(uri)) return true;
            }
        } catch (RuntimeException ignored) {
            // Fall through.
        }
        return false;
    }

    private void setChromeVisible(boolean visible) {
        chromeVisible = visible;
        topBar.setVisibility(visible ? View.VISIBLE : View.GONE);
    }

    // ---------------------------------------------------------------------
    // Developer / About
    // ---------------------------------------------------------------------

    private void showAboutDialog() {
        View content = LayoutInflater.from(this).inflate(R.layout.dialog_about, null, false);
        TextView versionView = content.findViewById(R.id.aboutVersion);
        versionView.setText(getString(R.string.about_version, getAppVersionName()));
        content.findViewById(R.id.aboutWebsite).setOnClickListener(v -> openWebsite());

        new AlertDialog.Builder(this)
                .setView(content)
                .setPositiveButton(R.string.about_close, null)
                .show();
    }

    private void openWebsite() {
        Intent browser = new Intent(Intent.ACTION_VIEW, Uri.parse(getString(R.string.developer_website_url)));
        try {
            startActivity(browser);
        } catch (ActivityNotFoundException e) {
            Toast.makeText(this, R.string.link_open_failed, Toast.LENGTH_SHORT).show();
        }
    }

    @SuppressWarnings("deprecation")
    private String getAppVersionName() {
        try {
            PackageInfo info;
            if (Build.VERSION.SDK_INT >= 33) {
                info = getPackageManager().getPackageInfo(getPackageName(), PackageManager.PackageInfoFlags.of(0));
            } else {
                info = getPackageManager().getPackageInfo(getPackageName(), 0);
            }
            return info.versionName != null ? info.versionName : "";
        } catch (PackageManager.NameNotFoundException e) {
            return "";
        }
    }

    // ---------------------------------------------------------------------
    // PdfView.Listener
    // ---------------------------------------------------------------------

    @Override
    public void onDocumentOpened(int pageCount) {
        opening = false;
        hasDocument = true;
        openAttemptFromRecent = false;
        loadingOverlay.setVisibility(View.GONE);
        emptyState.setVisibility(View.GONE);
        setChromeVisible(true);
        pagePill.setVisibility(View.VISIBLE);
        titleView.setText(currentName);

        if (currentUri != null && isUriPersistable(currentUri)) {
            prefs.edit()
                    .putString(KEY_LAST_URI, currentUri.toString())
                    .putString(KEY_LAST_NAME, currentName)
                    .apply();
        }
        onPageChanged(0, pageCount);
    }

    @Override
    public void onDocumentOpenFailed() {
        opening = false;
        hasDocument = false;
        if (openAttemptFromRecent) {
            prefs.edit().remove(KEY_LAST_URI).remove(KEY_LAST_NAME).apply();
        }
        openAttemptFromRecent = false;
        showEmpty(getString(R.string.open_failed));
    }

    @Override
    public void onPageChanged(int pageIndex, int pageCount) {
        String text = getString(R.string.page_counter, pageIndex + 1, pageCount);
        pagePill.setText(text);
        pagePill.setContentDescription(getString(R.string.page_description, pageIndex + 1, pageCount));
    }

    @Override
    public void onTap() {
        if (!hasDocument) return;
        setChromeVisible(!chromeVisible);
    }
}
