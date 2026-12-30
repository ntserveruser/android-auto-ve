package com.aaproxy.ev;

import android.app.Activity;
import android.os.Bundle;

/** Point d'entrée USB, sans interface : Android accorde l'accès à l'accessoire, on lance le relais. */
public final class UsbActivity extends Activity {
    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        PreviewActivity.closeIfOpen(); // la vraie voiture passe avant l'aperçu
        RelayService.start(this);
        finish();
    }
}
