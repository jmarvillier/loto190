package fr.loto190.app;

import android.Manifest;
import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;
import android.speech.tts.Voice;
import android.telephony.PhoneStateListener;
import android.telephony.TelephonyCallback;
import android.telephony.TelephonyManager;
import android.view.WindowManager;
import androidx.activity.OnBackPressedCallback;
import androidx.annotation.RequiresApi;
import com.getcapacitor.JSArray;
import com.getcapacitor.JSObject;
import com.getcapacitor.PermissionState;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;
import com.getcapacitor.annotation.Permission;
import com.getcapacitor.annotation.PermissionCallback;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Tout ce qu'une page web ne sait pas faire sur Android : repérer un appel, garder l'écran allumé
 * pendant le tirage automatique et parler avec la synthèse vocale du téléphone.
 *
 * Un appel est repéré de deux façons complémentaires :
 *  - l'état du téléphone, si l'utilisateur l'autorise (marche aussi en vibreur ou silencieux) ;
 *  - la perte du « focus audio », sans autorisation (appel qui sonne ou décroché, WhatsApp, etc.).
 *
 * Tout l'état est lu et modifié sur le thread principal.
 */
@CapacitorPlugin(
    name = "Loto",
    permissions = @Permission(alias = LotoPlugin.PHONE, strings = { Manifest.permission.READ_PHONE_STATE })
)
public class LotoPlugin extends Plugin {

    static final String PHONE = "phone";
    private static final AudioAttributes SPEECH = new AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        .build();

    private final Handler main = new Handler(Looper.getMainLooper());
    private final AudioManager.OnAudioFocusChangeListener focusListener = this::onAudioFocusChange;

    private AudioManager audio;
    private TelephonyManager phone;
    private AudioFocusRequest focusRequest;
    private Runnable unwatchPhone;
    private boolean drawing = false;

    private TextToSpeech tts;
    private boolean ttsReady = false;
    private int ttsAttempt = 0; // ignore la réponse tardive d'une connexion abandonnée
    private List<Runnable> waitingForTts = new ArrayList<>();
    private final Map<String, PluginCall> speaking = new HashMap<>();
    private int utterance = 0;

    @Override
    public void load() {
        audio = (AudioManager) getContext().getSystemService(Context.AUDIO_SERVICE);
        phone = (TelephonyManager) getContext().getSystemService(Context.TELEPHONY_SERVICE);
        initTts();
        getActivity()
            .getOnBackPressedDispatcher()
            .addCallback(
                getActivity(),
                new OnBackPressedCallback(true) {
                    @Override
                    public void handleOnBackPressed() {
                        if (hasListeners("back")) notifyListeners("back", new JSObject());
                        else getActivity().moveTaskToBack(true);
                    }
                }
            );
    }

    @Override
    protected void handleOnStop() {
        interrupt("background");
        if (tts != null) tts.stop();
    }

    @Override
    protected void handleOnDestroy() {
        endDrawing();
        if (tts != null) tts.shutdown();
    }

    // ── Tirage automatique ─────────────────────────────────────────────────

    /** Vrai tant que l'utilisateur n'a pas encore répondu à la demande d'accès au téléphone. */
    @PluginMethod
    public void needsPhonePermission(PluginCall call) {
        call.resolve(new JSObject().put("value", hasTelephony() && getPermissionState(PHONE) == PermissionState.PROMPT));
    }

    @PluginMethod
    public void requestPhonePermission(PluginCall call) {
        requestPermissionForAlias(PHONE, call, "onPhonePermission");
    }

    @PermissionCallback
    private void onPhonePermission(PluginCall call) {
        call.resolve();
    }

    /** Démarre la surveillance. Répond started=false si un appel ou un autre son est déjà en cours. */
    @PluginMethod
    public void start(PluginCall call) {
        main.post(() -> {
            String refusal = null;
            if (isCallAudio()) refusal = "call";
            else if (!drawing && !requestFocus()) refusal = "audio";
            if (refusal != null) {
                call.resolve(new JSObject().put("started", false).put("reason", refusal));
                return;
            }
            drawing = true;
            getActivity().getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            if (unwatchPhone == null) watchPhone();
            call.resolve(new JSObject().put("started", true));
        });
    }

    @PluginMethod
    public void stop(PluginCall call) {
        main.post(() -> {
            endDrawing();
            call.resolve();
        });
    }

    @PluginMethod
    public void minimize(PluginCall call) {
        main.post(() -> {
            getActivity().moveTaskToBack(true);
            call.resolve();
        });
    }

    private void interrupt(String reason) {
        if (!drawing) return;
        endDrawing();
        if (tts != null) tts.stop();
        notifyListeners("interrupted", new JSObject().put("reason", reason));
    }

    private void endDrawing() {
        drawing = false;
        getActivity().getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        abandonFocus();
        if (unwatchPhone != null) unwatchPhone.run();
        unwatchPhone = null;
    }

    // ── Détection des appels ───────────────────────────────────────────────

    private boolean isCallAudio() {
        int mode = audio.getMode();
        return mode == AudioManager.MODE_RINGTONE || mode == AudioManager.MODE_IN_CALL || mode == AudioManager.MODE_IN_COMMUNICATION;
    }

    private void onAudioFocusChange(int change) {
        // Une simple notification (CAN_DUCK) n'interrompt pas la partie.
        if (change == AudioManager.AUDIOFOCUS_LOSS || change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) {
            interrupt(isCallAudio() ? "call" : "audio");
        }
    }

    @SuppressWarnings("deprecation")
    private boolean requestFocus() {
        // MAY_DUCK : une musique d'ambiance baisse au lieu de s'arrêter.
        int gain = AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK;
        int result;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            focusRequest = new AudioFocusRequest.Builder(gain)
                .setAudioAttributes(SPEECH)
                .setOnAudioFocusChangeListener(focusListener, main)
                .build();
            result = audio.requestAudioFocus(focusRequest);
        } else {
            result = audio.requestAudioFocus(focusListener, AudioManager.STREAM_MUSIC, gain);
        }
        return result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED;
    }

    @SuppressWarnings("deprecation")
    private void abandonFocus() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            if (focusRequest != null) audio.abandonAudioFocusRequest(focusRequest);
            focusRequest = null;
        } else {
            audio.abandonAudioFocus(focusListener);
        }
    }

    private boolean hasTelephony() {
        return phone != null && phone.getPhoneType() != TelephonyManager.PHONE_TYPE_NONE;
    }

    private void onCallState(int state) {
        if (state != TelephonyManager.CALL_STATE_IDLE) interrupt("call");
    }

    private void watchPhone() {
        if (!hasTelephony() || getPermissionState(PHONE) != PermissionState.GRANTED) return;
        // Android signale aussitôt l'état actuel : un appel déjà en cours est donc repéré.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) watchPhoneModern();
        else watchPhoneLegacy();
    }

    @RequiresApi(Build.VERSION_CODES.S)
    private void watchPhoneModern() {
        class Watcher extends TelephonyCallback implements TelephonyCallback.CallStateListener {

            @Override
            public void onCallStateChanged(int state) {
                onCallState(state);
            }
        }
        Watcher watcher = new Watcher();
        phone.registerTelephonyCallback(getContext().getMainExecutor(), watcher);
        unwatchPhone = () -> phone.unregisterTelephonyCallback(watcher);
    }

    @SuppressWarnings("deprecation")
    private void watchPhoneLegacy() {
        PhoneStateListener watcher = new PhoneStateListener() {
            @Override
            public void onCallStateChanged(int state, String number) {
                onCallState(state);
            }
        };
        phone.listen(watcher, PhoneStateListener.LISTEN_CALL_STATE);
        unwatchPhone = () -> phone.listen(watcher, PhoneStateListener.LISTEN_NONE);
    }

    // ── Voix ───────────────────────────────────────────────────────────────

    private void initTts() {
        ttsReady = false;
        int attempt = ++ttsAttempt;
        tts = new TextToSpeech(
            getContext(),
            (status) ->
                main.post(() -> {
                    if (attempt == ttsAttempt) onTtsInit(status);
                })
        );
    }

    private void onTtsInit(int status) {
        ttsReady = true;
        if (status == TextToSpeech.SUCCESS) {
            tts.setAudioAttributes(SPEECH);
            tts.setSpeechRate(0.95f);
            tts.setOnUtteranceProgressListener(
                new UtteranceProgressListener() {
                    @Override
                    public void onStart(String id) {}

                    @Override
                    public void onDone(String id) {
                        main.post(() -> finishSpeech(id, true));
                    }

                    @Override
                    @SuppressWarnings("deprecation")
                    public void onError(String id) {
                        main.post(() -> finishSpeech(id, false));
                    }

                    @Override
                    public void onStop(String id, boolean interrupted) {
                        main.post(() -> finishSpeech(id, false));
                    }
                }
            );
        }
        List<Runnable> waiting = waitingForTts;
        waitingForTts = new ArrayList<>();
        for (Runnable task : waiting) task.run();
    }

    private void whenTtsReady(Runnable task) {
        main.post(() -> {
            if (ttsReady) task.run();
            else waitingForTts.add(task);
        });
    }

    private void finishSpeech(String id, boolean done) {
        PluginCall call = speaking.remove(id);
        if (call != null) call.resolve(new JSObject().put("done", done));
    }

    /** Annonce un texte (en coupant l'annonce en cours) et répond quand elle est terminée. */
    @PluginMethod
    public void speak(PluginCall call) {
        whenTtsReady(() -> {
            String wanted = call.getString("voice");
            Voice voice = null;
            for (Voice v : frenchVoices()) if (v.getName().equals(wanted)) voice = v;
            if (voice != null) tts.setVoice(voice);
            else tts.setLanguage(java.util.Locale.FRANCE);

            String id = "loto-" + ++utterance;
            speaking.put(id, call);
            if (tts.speak(call.getString("text", ""), TextToSpeech.QUEUE_FLUSH, new Bundle(), id) != TextToSpeech.SUCCESS) {
                finishSpeech(id, false);
                // Le moteur vocal a pu être tué ou mis à jour : on s'y reconnecte pour l'annonce suivante.
                tts.shutdown();
                initTts();
            }
        });
    }

    @PluginMethod
    public void stopSpeech(PluginCall call) {
        main.post(() -> {
            tts.stop();
            call.resolve();
        });
    }

    @PluginMethod
    public void getVoices(PluginCall call) {
        whenTtsReady(() -> {
            JSArray list = new JSArray();
            for (Voice v : frenchVoices()) {
                list.put(
                    new JSObject()
                        .put("id", v.getName())
                        .put("country", v.getLocale().getDisplayCountry(java.util.Locale.FRENCH))
                        .put("lang", v.getLocale().toLanguageTag())
                        .put("online", v.isNetworkConnectionRequired())
                );
            }
            call.resolve(new JSObject().put("voices", list));
        });
    }

    private List<Voice> frenchVoices() {
        List<Voice> result = new ArrayList<>();
        Set<Voice> all = null;
        try {
            all = tts.getVoices();
        } catch (RuntimeException e) {
            // Certains moteurs vocaux échouent ici ; la voix française par défaut reste utilisable.
        }
        if (all == null) return result;
        for (Voice v : all) {
            Set<String> features = v.getFeatures();
            boolean installed = features == null || !features.contains(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED);
            String language = v.getLocale().getLanguage();
            if (installed && (language.equals("fr") || language.equals("fra"))) result.add(v);
        }
        return result;
    }
}
