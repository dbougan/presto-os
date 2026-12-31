package org.presto.system;

import android.app.Activity;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.ConnectivityManager;
import android.net.wifi.WifiConfiguration;
import android.net.wifi.WifiManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.RemoteException;
import android.os.SystemClock;
import android.text.InputType;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;

import org.presto.api.ISystem;

/**
 * The first screen of a fresh phone: the Wi-Fi form, the server's
 * address (the build's is filled in), then "Loading" with the phone's short
 * code until an admin has approved it, then the controls app's home screen.
 * The address can be corrected until then. The password is typed here so that it is
 * neither in the system image nor on the server.
 */
public final class SetupActivity extends Activity {
    private static final String TAG = "Presto.Setup";
    private static final int TEXT = 0xff9a9a9a, FAINT = 0xff808080;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private EditText name, password;
    private TextView title, message, joinButton, saveButton, changeButton, banner;
    private LinearLayout page;
    private View form, serverForm, spinner;
    private final java.util.List<ServerAddress> servers = new java.util.ArrayList<>();
    private final java.util.List<EditText> serverFields = new java.util.ArrayList<>();
    private boolean changing, checking; // the server's address
    private String serverProblem = "";
    private long triedAt; // 0: not yet, 1: failed at once
    private ISystem system;
    private final ServiceConnection connection = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName n, IBinder b) { system = ISystem.Stub.asInterface(b); }

        @Override
        public void onServiceDisconnected(ComponentName n) { system = null; }
    };
    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            Kiosk.enter(SetupActivity.this);
            show();
            ui.postDelayed(this, 2_000);
        }
    };

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        WindowManager.LayoutParams p = getWindow().getAttributes();
        p.screenBrightness = 0.25f;
        getWindow().setAttributes(p);
        setContentView(content());
        bindService(new Intent(this, SystemService.class), connection, BIND_AUTO_CREATE);
    }

    @Override
    protected void onDestroy() {
        unbindService(connection);
        super.onDestroy();
    }

    @Override
    protected void onResume() {
        super.onResume();
        ui.post(tick);
    }

    @Override
    protected void onPause() {
        ui.removeCallbacks(tick);
        try {
            if (system != null) system.bannerShown("");
        } catch (RemoteException e) {
            // it is starting again
        }
        super.onPause();
    }

    @Override
    public void onWindowFocusChanged(boolean focus) {
        super.onWindowFocusChanged(focus);
        WindowInsetsController c = getWindow().getInsetsController();
        if (!focus || c == null) return;
        c.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
        c.hide(WindowInsets.Type.systemBars());
    }

    private View content() {
        LinearLayout v = new LinearLayout(this);
        v.setOrientation(LinearLayout.VERTICAL);
        page = v;
        spinner = new ProgressBar(this);
        LinearLayout.LayoutParams sp = new LinearLayout.LayoutParams(dp(48), dp(48));
        sp.bottomMargin = dp(16);
        v.addView(spinner, sp);
        title = text("", 28, TEXT);
        v.addView(title);
        message = text("", 18, TEXT);
        v.addView(message);
        LinearLayout f = new LinearLayout(this);
        f.setOrientation(LinearLayout.VERTICAL);
        f.addView(text("Wi-Fi name", 15, FAINT));
        name = field("Presto", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        f.addView(name);
        f.addView(text("Wi-Fi password", 15, FAINT));
        password = field("", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD);
        password.setImeOptions(EditorInfo.IME_ACTION_DONE);
        password.setOnEditorActionListener((t, a, e) -> { join(); return true; });
        f.addView(password);
        joinButton = button("Join", this::join);
        f.addView(joinButton, below());
        form = f;
        v.addView(f);
        serverForm = serverForm();
        v.addView(serverForm);
        changeButton = button("Change server address", () -> { changing = true; fillServers(); show(); });
        changeButton.setTextSize(16);
        LinearLayout.LayoutParams cp = new LinearLayout.LayoutParams(-2, -2);
        cp.topMargin = dp(32);
        v.addView(changeButton, cp);
        ScrollView s = new ScrollView(this);
        s.setFillViewport(true); // so that "Loading" can be in the middle
        s.addView(v);

        // Below everything, never scrolled away: the banner, if there is one, for
        // notices that people near the phone must be able to see.
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.BLACK);
        root.addView(s, new LinearLayout.LayoutParams(-1, 0, 1));
        banner = new TextView(this);
        banner.setTextColor(0xffd0d0d0);
        banner.setTextSize(17);
        banner.setGravity(Gravity.CENTER);
        banner.setPadding(dp(16), dp(8), dp(16), dp(10));
        root.addView(banner, new LinearLayout.LayoutParams(-1, -2));
        root.setOnApplyWindowInsetsListener((x, in) -> { // the camera and the keyboard
            android.graphics.Insets i = in.getInsets(WindowInsets.Type.displayCutout() | WindowInsets.Type.ime());
            root.setPadding(i.left, 0, i.right, i.bottom);
            return in;
        });
        return root;
    }

    private View serverForm() {
        Core.setupServers(this, servers);
        LinearLayout f = new LinearLayout(this);
        f.setOrientation(LinearLayout.VERTICAL);
        for (ServerAddress a : servers) {
            f.addView(text(a.label, 15, FAINT));
            EditText e = field("", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
            e.setImeOptions(EditorInfo.IME_ACTION_DONE);
            e.setOnEditorActionListener((t, x, y) -> { useServers(); return true; });
            serverFields.add(e);
            f.addView(e);
        }
        saveButton = button("Continue", this::useServers);
        f.addView(saveButton, below());
        fillServers();
        return f;
    }

    private void fillServers() {
        serverProblem = "";
        for (int i = 0; i < servers.size(); i++) serverFields.get(i).setText(ServerUrl.shown(servers.get(i).suggested()));
    }

    /** Is a server still without an address that someone has confirmed? */
    private boolean serverMissing() {
        for (ServerAddress a : servers) if (a.get().isEmpty()) return true;
        return false;
    }

    /** Asks every server first; nothing is kept unless all of them are ours. */
    private void useServers() {
        if (checking) return; // also reached with the keyboard's Done key
        String[] urls = new String[servers.size()];
        for (int i = 0; i < urls.length; i++) {
            if (servers.get(i).locked()) continue;
            urls[i] = ServerUrl.clean(serverFields.get(i).getText().toString());
            if (urls[i] == null) {
                serverProblem = servers.get(i).label + ": enter an IP address or a name.";
                show();
                return;
            }
        }
        getSystemService(InputMethodManager.class).hideSoftInputFromWindow(serverForm.getWindowToken(), 0);
        checking = true;
        show();
        new Thread(() -> {
            StringBuilder wrong = new StringBuilder();
            for (int i = 0; i < urls.length; i++) {
                String why = urls[i] == null ? null : servers.get(i).check(this, urls[i]);
                if (why != null) wrong.append(wrong.length() == 0 ? "" : "\n").append(servers.get(i).label).append(": ").append(why);
            }
            if (wrong.length() == 0) {
                try {
                    for (int i = 0; i < urls.length; i++) if (urls[i] != null) servers.get(i).save(urls[i]);
                } catch (java.io.IOException e) {
                    Log.w(TAG, "saving the server's address: " + e);
                    wrong.append("Not saved. Try again.");
                }
            }
            ui.post(() -> {
                checking = false;
                serverProblem = wrong.toString();
                if (wrong.length() == 0) changing = false;
                show();
            });
        }, "server check").start();
    }

    private void show() {
        boolean approved = new Identity(getFilesDir()).enrolled();
        ComponentName home = approved ? Kiosk.controlsHome(this) : null;
        showBanner();
        if (home != null) {
            startActivity(new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME).setComponent(home)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            return;
        }
        boolean online = getSystemService(ConnectivityManager.class).getActiveNetwork() != null;
        boolean wifi = !approved && !online, server = !approved && online && (changing || serverMissing());
        boolean ask = wifi || server;
        form.setVisibility(wifi ? View.VISIBLE : View.GONE);
        serverForm.setVisibility(server ? View.VISIBLE : View.GONE);
        changeButton.setVisibility(!approved && !ask ? View.VISIBLE : View.GONE);
        for (int i = 0; i < servers.size(); i++) serverFields.get(i).setEnabled(!checking && !servers.get(i).locked());
        saveButton.setEnabled(!checking);
        saveButton.setAlpha(checking ? 0.4f : 1f);
        spinner.setVisibility(ask ? View.GONE : View.VISIBLE);
        // The form starts at the top, above the keyboard; "Loading" is in the middle.
        page.setGravity(ask ? Gravity.TOP | Gravity.START : Gravity.CENTER);
        page.setPadding(dp(28), dp(ask ? 64 : 24), dp(28), dp(24));
        title.setGravity(ask ? Gravity.START : Gravity.CENTER);
        message.setGravity(ask ? Gravity.START : Gravity.CENTER);
        message.setTypeface(ask ? Typeface.DEFAULT : Typeface.MONOSPACE);
        title.setText(ask ? "First start" : "Loading");
        joinButton.setEnabled(!connecting());
        joinButton.setAlpha(connecting() ? 0.4f : 1f);
        if (approved) {
            message.setText("");
        } else if (server) {
            password.setText("");
            message.setText(checking ? "Checking…" : serverProblem.isEmpty() ? "Which server does this phone belong to?" : serverProblem);
        } else if (online) {
            password.setText("");
            message.setText(code());
        } else if (triedAt == 0) {
            message.setText("Connect this phone to its Wi-Fi.");
        } else if (connecting()) {
            message.setText("Connecting…");
        } else {
            message.setText("No connection. Check the name and the password and try again.");
        }
    }

    /** The start of the phone's ID, to compare with the server's page. */
    private String code() {
        try {
            return Core.approvalCode(this);
        } catch (Exception e) {
            return ""; // the main process is still making the key
        }
    }

    private void showBanner() {
        ISystem s = system;
        if (s == null) return;
        try {
            String t = s.persistentBanner();
            banner.setText(t);
            banner.setVisibility(t.isEmpty() ? View.GONE : View.VISIBLE);
            s.bannerShown(banner.isShown() || t.isEmpty() ? t : "");
        } catch (RemoteException e) {
            // it is starting again
        }
    }

    /** Joining again meanwhile would start the attempt over. */
    private boolean connecting() { return triedAt > 1 && SystemClock.elapsedRealtime() - triedAt < 30_000; }

    /** As device owner the app may add networks; hidden, WPA3, factory MAC. */
    @SuppressWarnings("deprecation")
    private void join() {
        if (connecting()) return; // also reached with the keyboard's Done key
        String ssid = name.getText().toString().trim(), pw = password.getText().toString();
        if (ssid.isEmpty() || pw.length() < 8) {
            triedAt = 1;
            message.setText("The password has at least 8 characters.");
            return;
        }
        getSystemService(InputMethodManager.class).hideSoftInputFromWindow(password.getWindowToken(), 0);
        try {
            WifiManager w = getSystemService(WifiManager.class);
            WifiConfiguration c = new WifiConfiguration();
            c.SSID = "\"" + ssid + "\"";
            c.preSharedKey = "\"" + pw + "\"";
            c.hiddenSSID = true;
            c.setSecurityParams(WifiConfiguration.SECURITY_TYPE_SAE);
            c.macRandomizationSetting = WifiConfiguration.RANDOMIZATION_NONE;
            int id = w.addNetwork(c);
            if (id < 0) throw new IllegalStateException("not accepted");
            w.enableNetwork(id, true);
            w.reconnect();
            triedAt = SystemClock.elapsedRealtime();
        } catch (RuntimeException e) {
            Log.w(TAG, "adding the network: " + e);
            triedAt = 1;
        }
        show();
    }

    private TextView button(String label, Runnable action) {
        TextView t = text(label, 20, TEXT);
        t.setGravity(Gravity.CENTER);
        t.setPadding(dp(20), dp(16), dp(20), dp(16));
        t.setBackground(outline());
        t.setOnClickListener(x -> action.run());
        return t;
    }

    private LinearLayout.LayoutParams below() {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(-1, -2);
        p.topMargin = dp(24);
        return p;
    }

    private EditText field(String value, int type) {
        EditText e = new EditText(this);
        e.setInputType(type);
        e.setSingleLine(true);
        e.setText(value);
        e.setTextColor(TEXT);
        e.setTextSize(20);
        e.setBackground(outline());
        e.setPadding(dp(16), dp(14), dp(16), dp(14));
        return e;
    }

    private GradientDrawable outline() {
        GradientDrawable g = new GradientDrawable();
        g.setColor(Color.BLACK);
        g.setStroke(dp(1), FAINT);
        g.setCornerRadius(dp(12));
        return g;
    }

    private TextView text(String s, int sp, int color) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(sp);
        t.setTextColor(color);
        t.setPadding(0, dp(14), 0, dp(6));
        return t;
    }

    private int dp(float v) { return Math.round(v * getResources().getDisplayMetrics().density); }

    /** This is the root: Back goes nowhere. */
    @Override
    public void onBackPressed() {}
}
