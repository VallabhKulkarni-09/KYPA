package com.notificationmirror.helpertest;

import android.app.Activity;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.widget.TextView;

/**
 * Posts synthetic notifications. Only synthetic text, never real content.
 *
 * <pre>
 * # one notification (instrumented listener test)
 * adb shell am start -n com.notificationmirror.helpertest/.PostActivity --es mode single --es tag nm-it --ei id 4242
 * # 20 notifications 5 s apart for the latency row of the device report (task 18.1)
 * adb shell am start -n com.notificationmirror.helpertest/.PostActivity --es mode latency
 * </pre>
 *
 * In latency mode each title is "Latency test N/20" and the text carries the posting time in
 * epoch milliseconds, so the browser display time can be compared on one reference clock.
 */
public class PostActivity extends Activity {
    static final String CHANNEL = "helper";
    static final int LATENCY_COUNT = 20;
    static final long LATENCY_INTERVAL_MS = 5_000L;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private TextView status;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        status = new TextView(this);
        status.setPadding(32, 32, 32, 32);
        setContentView(status);
        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel(CHANNEL, "Helper test", NotificationManager.IMPORTANCE_DEFAULT));
        handle(getIntent());
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        handle(intent);
    }

    private void handle(Intent intent) {
        String mode = intent.getStringExtra("mode");
        if ("latency".equals(mode)) {
            for (int i = 0; i < LATENCY_COUNT; i++) {
                final int n = i + 1;
                handler.postDelayed(() -> {
                    long now = System.currentTimeMillis();
                    post("latency", 9000 + n, "Latency test " + n + "/" + LATENCY_COUNT, "postedAtMs=" + now);
                    status.setText("Posted " + n + "/" + LATENCY_COUNT + " at " + now);
                }, i * LATENCY_INTERVAL_MS);
            }
            status.setText("Latency run started");
        } else {
            String tag = intent.getStringExtra("tag");
            int id = intent.getIntExtra("id", 4242);
            post(tag, id, "Helper test", "Synthetic helper notification");
            status.setText("Posted id=" + id + " tag=" + tag);
        }
    }

    private void post(String tag, int id, String title, String text) {
        Notification n = new Notification.Builder(this, CHANNEL)
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setContentTitle(title)
                .setContentText(text)
                .build();
        getSystemService(NotificationManager.class).notify(tag, id, n);
    }
}
