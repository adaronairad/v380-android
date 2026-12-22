package com.example.v380cam;

import android.app.Activity;
import android.graphics.Insets;
import android.os.Build;
import android.view.WindowInsets;
import android.content.Intent;
import android.os.Bundle;
import android.text.method.PasswordTransformationMethod;
import android.view.View;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.TextView;

public class MainActivity extends Activity {
    private EditText etIp, etPort, etUsername, etPassword, etDeviceId;
    private TextView tvStatus;
    private Button btnConnect, btnPassword;
    private boolean passwordVisible;

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);
        WindowInsetsHelper.apply(this, findViewById(R.id.connectRoot));
        etIp = findViewById(R.id.etIp);
        etPort = findViewById(R.id.etPort);
        etUsername = findViewById(R.id.etUsername);
        etPassword = findViewById(R.id.etPassword);
        etDeviceId = findViewById(R.id.etDeviceId);
        tvStatus = findViewById(R.id.tvStatus);
        btnConnect = findViewById(R.id.btnConnect);
        btnPassword = findViewById(R.id.btnPassword);

        if (savedInstanceState == null) {
            etIp.setText("192.168.1.1");
            etPort.setText("8800");
            etUsername.setText("admin");
        }
        btnPassword.setOnClickListener(v -> {
            passwordVisible = !passwordVisible;
            etPassword.setTransformationMethod(passwordVisible ? null :
                PasswordTransformationMethod.getInstance());
            etPassword.setSelection(etPassword.length());
            btnPassword.setText(passwordVisible ? "Hide" : "Show");
            btnPassword.setContentDescription(passwordVisible ? "Hide password" : "Show password");
        });
        btnConnect.setOnClickListener(v -> connect());
    }

    @Override protected void onResume() {
        super.onResume();
        if (btnConnect != null) btnConnect.setEnabled(true);
    }

    private void error(EditText field, String message) {
        tvStatus.setText(message);
        tvStatus.setVisibility(View.VISIBLE);
        field.requestFocus();
        field.setError(message);
    }

    private void connect() {
        tvStatus.setVisibility(View.GONE);
        String ip = etIp.getText().toString().trim();
        String port = etPort.getText().toString().trim();
        String username = etUsername.getText().toString().trim();
        String password = etPassword.getText().toString();
        String deviceId = etDeviceId.getText().toString().trim();

        if (ip.isEmpty()) {
            error(etIp, "Enter the camera IP address."); return;
        }
        if (port.isEmpty()) port = "8800";
        try {
            int p = Integer.parseInt(port);
            if (p < 1 || p > 65535) throw new NumberFormatException();
        } catch (NumberFormatException e) {
            error(etPort, "Enter a port from 1 to 65535."); return;
        }
        try {
            if (Integer.parseInt(deviceId) <= 0) throw new NumberFormatException();
        } catch (NumberFormatException e) {
            error(etDeviceId, "Enter a valid numeric device ID."); return;
        }
        if (username.isEmpty()) username = "admin";

        View focused = getCurrentFocus();
        InputMethodManager keyboard = (InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
        if (keyboard != null && focused != null)
            keyboard.hideSoftInputFromWindow(focused.getWindowToken(), 0);

        // Preserve the original protocol's string-based Activity extras.
        Intent intent = new Intent(this, StreamActivity.class);
        intent.putExtra("ip", ip);
        intent.putExtra("port", port);
        intent.putExtra("username", username);
        intent.putExtra("password", password);
        intent.putExtra("deviceId", deviceId);
        btnConnect.setEnabled(false);
        startActivity(intent);
    }
}

// Android 15 enforces edge-to-edge for apps targeting API 35.
final class WindowInsetsHelper {
    private WindowInsetsHelper() {}
    static void apply(Activity activity, View root) {
        if (Build.VERSION.SDK_INT < 35) return;
        activity.getWindow().setDecorFitsSystemWindows(false);
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            Insets bars = insets.getInsets(WindowInsets.Type.systemBars()
                    | WindowInsets.Type.displayCutout() | WindowInsets.Type.ime());
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom);
            return insets;
        });
        root.requestApplyInsets();
    }
}
