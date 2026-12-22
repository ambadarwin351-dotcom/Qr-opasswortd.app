package com.dentsu.qr;

import android.os.Bundle;

import com.getcapacitor.BridgeActivity;

public class MainActivity extends BridgeActivity {
    @Override
    public void onCreate(Bundle savedInstanceState) {
        registerPlugin(WifiQrPlugin.class);
        super.onCreate(savedInstanceState);
    }
}
