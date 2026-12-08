package com.eso.systembridge;

import android.app.Activity;
import android.graphics.Color;
import android.os.Bundle;
import android.text.InputType;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

public class MainActivity extends Activity {

    private static final class ToggleItem {
        final String key;
        final String title;
        final String subtitle;
        final boolean defVal;

        ToggleItem(String key, String title, String subtitle, boolean defVal) {
            this.key = key;
            this.title = title;
            this.subtitle = subtitle;
            this.defVal = defVal;
        }
    }

    private static final ToggleItem[] ITEMS = new ToggleItem[]{
            new ToggleItem(
                    BridgePrefs.KEY_RECENTS_STEALTH,
                    "Recents Stealth Preview (com.termux)",
                    "Sembunyikan live preview Termux saat geser pelan ke atas (swipe-up tetap normal)",
                    true),
            new ToggleItem(
                    BridgePrefs.KEY_QUICK_SWITCH_BLOCK,
                    "Blokir Quick-Switch (Geser Kiri/Kanan)",
                    "Matikan gestur geser bar bawah antar-app tanpa mengganggu swipe-up",
                    false),
            new ToggleItem(
                    BridgePrefs.KEY_AUTO_MEDIA_PROJECTION,
                    "Auto-Allow MediaProjection",
                    "Izinkan rekam/capture layar otomatis untuk com.termux",
                    true),
            new ToggleItem(
                    BridgePrefs.KEY_AUTO_PERMISSIONS,
                    "Auto-Allow Runtime Permissions",
                    "Izinkan dialog izin Android otomatis untuk com.termux",
                    true),
            new ToggleItem(
                    BridgePrefs.KEY_ANTI_KILL,
                    "XOS Anti-Kill & Anti-Hibernate",
                    "Blokir BatteryLab & XOSLauncher agar tidak membunuh com.termux / com.eso.*",
                    true),
            new ToggleItem(
                    BridgePrefs.KEY_ONDEMAND_UNLOCK,
                    "On-Demand Unlock (SystemUI)",
                    "Izinkan root/Termux membuka lockscreen instan (setelah 1x unlock awal)",
                    true),
            new ToggleItem(
                    BridgePrefs.KEY_WIFI_UNLOCK,
                    "Auto-Unlock di Wi-Fi Terpercaya",
                    "Lewati pola/sidik jari selama tersambung ke SSID di bawah (setelah 1x unlock awal)",
                    false),
            new ToggleItem(
                    BridgePrefs.KEY_AUTO_HOME_BOOT,
                    "Auto-Home Eso:Launcher Pasca-Reboot",
                    "Langsung pindah ke Termux setelah 1x unlock pertama pasca-reboot",
                    true)
    };

    private static final ToggleItem[] SYSTEM_ITEMS = new ToggleItem[]{
            new ToggleItem(
                    BridgePrefs.KEY_BG_CLIPBOARD,
                    "Background Clipboard (com.termux)",
                    "Izinkan baca/tulis clipboard dari background & Virtual Display",
                    false),
            new ToggleItem(
                    BridgePrefs.KEY_BG_ACTIVITY_START,
                    "Bypass Background Activity & FGS",
                    "Izinkan Termux/com.eso.* buka Activity & ForegroundService dari background tanpa blokir",
                    false),
            new ToggleItem(
                    BridgePrefs.KEY_PHANTOM_IMMUNITY,
                    "Phantom Process & Freezer Immunity",
                    "Lindungi com.termux & NetHunter dari PhantomProcessKiller, cgroup Freezer, dan AppStandby",
                    true),
            new ToggleItem(
                    BridgePrefs.KEY_A11Y_SELF_HEAL,
                    "Accessibility Self-Healing",
                    "Cegah sistem/XOS menonaktifkan Accessibility service milik Termux/Eso secara diam-diam",
                    true),
            new ToggleItem(
                    BridgePrefs.KEY_NOTIF_STREAM,
                    "Instant Notification Stream",
                    "Kirim notifikasi masuk (OTP/alert) ke socket \\0eso_notif_stream secara async <1ms",
                    true),
            new ToggleItem(
                    BridgePrefs.KEY_VD_TRUSTED_AUDIO,
                    "Virtual Display Trusted & Audio Mute",
                    "Izinkan input penuh untuk FusionVD_* dan mute audio dari app yang berjalan di VD headless",
                    true)
    };

    private void addToggleRow(LinearLayout root, ToggleItem item, int pad) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setPadding(0, pad / 2, 0, pad / 2);

        LinearLayout textCol = new LinearLayout(this);
        textCol.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams colParams = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        textCol.setLayoutParams(colParams);

        TextView title = new TextView(this);
        title.setText(item.title);
        title.setTextColor(Color.WHITE);
        title.setTextSize(16f);
        textCol.addView(title);

        TextView desc = new TextView(this);
        desc.setText(item.subtitle);
        desc.setTextColor(Color.parseColor("#8B949E"));
        desc.setTextSize(12f);
        textCol.addView(desc);

        Switch sw = new Switch(this);
        sw.setChecked(BridgePrefs.isEnabled(this, item.key, item.defVal));
        sw.setOnCheckedChangeListener((btn, isChecked) -> {
            if (!BridgePrefs.setEnabled(this, item.key, isChecked)) {
                Toast.makeText(this, "Gagal menyimpan " + item.key, Toast.LENGTH_SHORT).show();
            }
        });

        row.addView(textCol);
        row.addView(sw);
        root.addView(row);
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        float density = getResources().getDisplayMetrics().density;
        int pad = Math.round(20 * density);
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(Color.parseColor("#0D1117"));

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(pad, pad, pad, pad);

        TextView header = new TextView(this);
        header.setText("Eso System Bridge");
        header.setTextColor(Color.WHITE);
        header.setTextSize(22f);
        root.addView(header);

        TextView sub = new TextView(this);
        sub.setText("Saklar live (tanpa reboot). Sinkron dengan settings global.");
        sub.setTextColor(Color.parseColor("#8B949E"));
        sub.setTextSize(13f);
        sub.setPadding(0, pad / 4, 0, pad);
        root.addView(sub);

        for (ToggleItem item : ITEMS) {
            addToggleRow(root, item, pad);
        }

        LinearLayout wifiBox = new LinearLayout(this);
        wifiBox.setOrientation(LinearLayout.VERTICAL);
        wifiBox.setPadding(Math.round(12 * density), pad / 3, 0, pad);

        EditText ssidInput = new EditText(this);
        ssidInput.setHint("SSID Wi-Fi terpercaya (pisah koma, misal: Rumah,Kantor)");
        ssidInput.setHintTextColor(Color.parseColor("#6E7681"));
        ssidInput.setTextColor(Color.WHITE);
        ssidInput.setBackgroundColor(Color.parseColor("#161B22"));
        int inputPad = Math.round(10 * density);
        ssidInput.setPadding(inputPad, inputPad, inputPad, inputPad);
        ssidInput.setInputType(InputType.TYPE_CLASS_TEXT);
        ssidInput.setText(BridgePrefs.getString(this, BridgePrefs.KEY_TRUSTED_WIFI_SSIDS, ""));
        wifiBox.addView(ssidInput);

        LinearLayout btnRow = new LinearLayout(this);
        btnRow.setOrientation(LinearLayout.HORIZONTAL);
        btnRow.setPadding(0, Math.round(8 * density), 0, 0);

        Button btnAddCurrent = new Button(this);
        btnAddCurrent.setText("+ Wi-Fi Sekarang");
        btnAddCurrent.setOnClickListener(v -> {
            String ssid = BridgePrefs.getCurrentWifiSsid(this);
            if (ssid.isEmpty()) {
                Toast.makeText(this, "Wi-Fi tidak tersambung / izin lokasi belum aktif", Toast.LENGTH_SHORT).show();
                return;
            }
            String cur = ssidInput.getText().toString().trim();
            boolean exists = false;
            for (String p : cur.split(",")) {
                if (p.trim().equals(ssid)) {
                    exists = true;
                    break;
                }
            }
            String next = cur.isEmpty() ? ssid : (exists ? cur : cur + "," + ssid);
            ssidInput.setText(next);
            if (BridgePrefs.setString(this, BridgePrefs.KEY_TRUSTED_WIFI_SSIDS, next)) {
                Toast.makeText(this, "Ditambahkan: " + ssid, Toast.LENGTH_SHORT).show();
            }
        });

        Button btnSaveSsid = new Button(this);
        btnSaveSsid.setText("Simpan SSID");
        btnSaveSsid.setOnClickListener(v -> {
            String val = ssidInput.getText().toString().trim();
            if (BridgePrefs.setString(this, BridgePrefs.KEY_TRUSTED_WIFI_SSIDS, val)) {
                Toast.makeText(this, "SSID tersimpan", Toast.LENGTH_SHORT).show();
            } else {
                Toast.makeText(this, "Gagal menyimpan SSID", Toast.LENGTH_SHORT).show();
            }
        });

        btnRow.addView(btnAddCurrent);
        btnRow.addView(btnSaveSsid);
        wifiBox.addView(btnRow);
        root.addView(wifiBox);

        TextView warnHeader = new TextView(this);
        warnHeader.setText("PERINGATAN (system_server / android)");
        warnHeader.setTextColor(Color.parseColor("#F0883E"));
        warnHeader.setTextSize(14f);
        warnHeader.setPadding(0, pad / 2, 0, Math.round(4 * density));
        root.addView(warnHeader);

        TextView warnDesc = new TextView(this);
        warnDesc.setText("Hati-hati: saklar di bawah berjalan di level Sistem Android (android). Pastikan scope 'Sistem Android' aktif di Vector dan uji setelah perubahan.");
        warnDesc.setTextColor(Color.parseColor("#D29922"));
        warnDesc.setTextSize(12f);
        warnDesc.setPadding(0, 0, 0, pad / 3);
        root.addView(warnDesc);

        for (ToggleItem item : SYSTEM_ITEMS) {
            addToggleRow(root, item, pad);
        }

        scroll.addView(root);
        setContentView(scroll);
    }
}
