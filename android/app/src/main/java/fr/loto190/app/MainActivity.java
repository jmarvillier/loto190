package fr.loto190.app;

import android.media.AudioManager;
import android.os.Bundle;
import com.getcapacitor.BridgeActivity;

public class MainActivity extends BridgeActivity {

    @Override
    public void onCreate(Bundle savedInstanceState) {
        registerPlugin(LotoPlugin.class);
        super.onCreate(savedInstanceState);
        // Les touches de volume règlent toujours le son des annonces, pas la sonnerie.
        setVolumeControlStream(AudioManager.STREAM_MUSIC);
    }
}
