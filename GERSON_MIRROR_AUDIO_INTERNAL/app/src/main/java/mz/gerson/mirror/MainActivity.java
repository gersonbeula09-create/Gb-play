package mz.gerson.mirror;

import android.app.*;
import android.content.*;
import android.media.*;
import android.media.projection.*;
import android.os.*;
import android.widget.*;
import org.webrtc.*;
import java.nio.ByteBuffer;
import java.util.*;

public class MainActivity extends Activity {
    private static final int CAPTURE_REQUEST = 7001;
    private static final int SAMPLE_RATE = 48000;
    private static final int FRAME_SAMPLES = 960;
    private MediaProjectionManager projectionManager;
    private PeerConnectionFactory factory;
    private PeerConnection peer;
    private DataChannel audioChannel;
    private VideoTrack videoTrack;
    private ScreenCapturerAndroid capturer;
    private AudioRecord playbackRecord;
    private Thread audioThread;
    private volatile boolean audioRunning = false;
    private EglBase egl;
    private EditText answerBox;
    private TextView status;
    private String offerJson = "";\n    private volatile boolean offerPublished = false;

    @Override public void onCreate(Bundle b) {
        super.onCreate(b);
        projectionManager = (MediaProjectionManager)getSystemService(MEDIA_PROJECTION_SERVICE);
        buildUi();
        initializeWebRtc();
    }

    private void buildUi() {
        LinearLayout l = new LinearLayout(this); l.setOrientation(1); l.setPadding(22,22,22,22);
        TextView title = new TextView(this); title.setText("GERSON MIRROR — ÁUDIO INTERNO"); title.setTextSize(21);
        status = new TextView(this);
        status.setText("PRONTO\\nToque em ESPELHAR ECRÃ e aceite a autorização do Android. Depois crie a ligação com o Chromebook.");
        status.setTextSize(16);
        Button start = new Button(this);
        start.setText("ESPELHAR ECRÃ");
        start.setTextSize(20);
        start.setAllCaps(true);
        start.setMinHeight((int)(64 * getResources().getDisplayMetrics().density));
        Button offer = new Button(this); offer.setText("CONECTAR AO CHROMEBOOK — CRIAR CÓDIGO");
        Button copy = new Button(this); copy.setText("COPIAR CÓDIGO DE LIGAÇÃO");
        answerBox = new EditText(this); answerBox.setHint("Cole aqui a resposta SDP do Chromebook"); answerBox.setMinLines(4);
        Button apply = new Button(this); apply.setText("APLICAR RESPOSTA DO CHROMEBOOK");
        Button stop = new Button(this); stop.setText("PARAR ESPELHAMENTO");
        l.addView(title); l.addView(status); l.addView(start); l.addView(offer); l.addView(copy); l.addView(answerBox); l.addView(apply); l.addView(stop);
        setContentView(l);
        start.setOnClickListener(v -> {
            if (capturer != null) {
                say("O espelhamento já está ativo. Para reiniciar, toque em PARAR ESPELHAMENTO.");
                return;
            }
            say("A aguardar autorização para espelhar o ecrã…");
            startActivityForResult(projectionManager.createScreenCaptureIntent(), CAPTURE_REQUEST);
        });
        offer.setOnClickListener(v -> createOffer());
        copy.setOnClickListener(v -> {
            if (offerJson.isEmpty()) return;
            ((android.content.ClipboardManager)getSystemService(CLIPBOARD_SERVICE)).setPrimaryClip(ClipData.newPlainText("SDP", offerJson));
            say("Oferta copiada. Cole no recetor compatível.");
        });
        apply.setOnClickListener(v -> applyAnswer());
        stop.setOnClickListener(v -> stopAll());
    }

    private void initializeWebRtc() {
        PeerConnectionFactory.initialize(PeerConnectionFactory.InitializationOptions.builder(this).createInitializationOptions());
        egl = EglBase.create();
        factory = PeerConnectionFactory.builder()
            .setVideoEncoderFactory(new DefaultVideoEncoderFactory(egl.getEglBaseContext(), true, true))
            .setVideoDecoderFactory(new DefaultVideoDecoderFactory(egl.getEglBaseContext()))
            .createPeerConnectionFactory();
    }

    @Override protected void onActivityResult(int req, int result, Intent data) {
        super.onActivityResult(req,result,data);
        if (req != CAPTURE_REQUEST || result != RESULT_OK || data == null) return;
        try {
            capturer = new ScreenCapturerAndroid(data, new MediaProjection.Callback() {
                @Override public void onStop() { say("Captura de ecrã terminada."); }
            });
            SurfaceTextureHelper helper = SurfaceTextureHelper.create("ScreenCapture", egl.getEglBaseContext());
            VideoSource source = factory.createVideoSource(true);
            capturer.initialize(helper, getApplicationContext(), source.getCapturerObserver());
            capturer.startCapture(1920,1080,60);
            videoTrack = factory.createVideoTrack("screen0", source);
            startPlaybackAudioCapture(data);
            say("Captura iniciada. O Android pode bloquear áudio de algumas aplicações.");
        } catch(Exception e) { say("Erro ao iniciar captura: " + e.getMessage()); }
    }

    private void startPlaybackAudioCapture(Intent projectionData) {
        if (Build.VERSION.SDK_INT < 29) { say("Áudio interno requer Android 10+."); return; }
        try {
            MediaProjection mp = projectionManager.getMediaProjection(RESULT_OK, projectionData);
            AudioPlaybackCaptureConfiguration config = new AudioPlaybackCaptureConfiguration.Builder(mp)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .build();
            int min = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
            int buffer = Math.max(min, FRAME_SAMPLES * 2 * 4);
            playbackRecord = new AudioRecord.Builder()
                .setAudioFormat(new AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(SAMPLE_RATE).setChannelMask(AudioFormat.CHANNEL_IN_MONO).build())
                .setBufferSizeInBytes(buffer)
                .setAudioPlaybackCaptureConfig(config).build();
            if (playbackRecord.getState() != AudioRecord.STATE_INITIALIZED) {
                say("O Android não permitiu iniciar a captura de áudio interno."); return;
            }
            playbackRecord.startRecording();
            audioRunning = true;
            audioThread = new Thread(() -> {
                byte[] frame = new byte[FRAME_SAMPLES * 2];
                while(audioRunning) {
                    int total = 0;
                    while(total < frame.length && audioRunning) {
                        int n = playbackRecord.read(frame, total, frame.length-total);
                        if(n > 0) total += n;
                        else if(n < 0) break;
                    }
                    if(total == frame.length) sendPcm(frame);
                }
            }, "PlaybackAudioCapture");
            audioThread.start();
            say("Captura de áudio interno ativa. O som será enviado pelo canal de dados.");
        } catch(Exception e) { say("Falha no áudio interno: " + e.getMessage()); }
    }

    private void sendPcm(byte[] pcm) {
        DataChannel ch = audioChannel;
        if (ch == null || ch.state() != DataChannel.State.OPEN) return;
        try { ch.send(new DataChannel.Buffer(ByteBuffer.wrap(pcm), true)); }
        catch(Exception ignored) {}
    }

    private void createOffer() {
        if (videoTrack == null) { say("Primeiro autorize a partilha do ecrã."); return; }
        PeerConnection.IceServer stun = PeerConnection.IceServer.builder("stun:stun.l.google.com:19302").createIceServer();\n        PeerConnection.RTCConfiguration cfg = new PeerConnection.RTCConfiguration(Collections.singletonList(stun));
        cfg.sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN;
        peer = factory.createPeerConnection(cfg, new PeerConnection.Observer() {
            public void onSignalingChange(PeerConnection.SignalingState s) {}
            public void onIceConnectionChange(PeerConnection.IceConnectionState s) { say("Ligação: " + s); }
            public void onIceConnectionReceivingChange(boolean b) {}
            public void onIceGatheringChange(PeerConnection.IceGatheringState s) { if (s == PeerConnection.IceGatheringState.COMPLETE) publishOffer(); }
            public void onIceCandidate(IceCandidate c) {}
            public void onIceCandidatesRemoved(IceCandidate[] c) {}
            public void onAddStream(MediaStream s) {}
            public void onRemoveStream(MediaStream s) {}
            public void onDataChannel(DataChannel d) {}
            public void onRenegotiationNeeded() {}
            public void onAddTrack(RtpReceiver r, MediaStream[] s) {}
            public void onConnectionChange(PeerConnection.PeerConnectionState s) {}
        });
        peer.addTrack(videoTrack, Collections.singletonList("screen"));
        DataChannel.Init init = new DataChannel.Init();
        init.ordered = false; init.maxRetransmits = 0;
        audioChannel = peer.createDataChannel("gerson-audio-pcm", init);
        peer.createOffer(new SdpObserver() {
            public void onCreateSuccess(SessionDescription d) {
                peer.setLocalDescription(new SdpObserver() {
                    public void onSetSuccess() {
                        offerPublished = false;\n                        if (peer.iceGatheringState() == PeerConnection.IceGatheringState.COMPLETE) publishOffer();\n                        new Handler(Looper.getMainLooper()).postDelayed(() -> { if (!offerPublished) say("A recolher dados de ligacao. Aguarde."); }, 12000);\n                    }, 2500);
                    }
                    public void onSetFailure(String e) { say("Erro SDP: " + e); }
                    public void onCreateSuccess(SessionDescription d) {}
                    public void onCreateFailure(String e) {}
                }, d);
            }
            public void onSetSuccess() {}
            public void onCreateFailure(String e) { say("Falha ao criar oferta: " + e); }
            public void onSetFailure(String e) {}
        }, new MediaConstraints());
    }

    private synchronized void publishOffer() {\n        if (offerPublished || peer == null) return;\n        SessionDescription local = peer.getLocalDescription();\n        if (local == null || local.description == null || local.description.isEmpty()) return;\n        offerJson = "{\\\"type\\\":\\\"offer\\\",\\\"sdp\\\":" + org.json.JSONObject.quote(local.description) + "}";\n        offerPublished = true;\n        say("Codigo completo pronto. Toque em COPIAR CODIGO DE LIGACAO.");\n    }\n\n    private void applyAnswer() {
        if(peer == null) return;
        try {
            org.json.JSONObject j = new org.json.JSONObject(answerBox.getText().toString());
            SessionDescription a = new SessionDescription(SessionDescription.Type.ANSWER, j.getString("sdp"));
            peer.setRemoteDescription(new SdpObserver() {
                public void onSetSuccess() { say("Resposta aplicada. A ligar ao Chromebook…"); }
                public void onSetFailure(String e) { say("Erro na resposta: " + e); }
                public void onCreateSuccess(SessionDescription d) {}
                public void onCreateFailure(String e) {}
            }, a);
        } catch(Exception e) { say("Resposta inválida. Cole o JSON completo."); }
    }

    private void stopAll() {
        audioRunning = false;
        if(playbackRecord != null) { try { playbackRecord.stop(); playbackRecord.release(); } catch(Exception ignored) {} playbackRecord = null; }
        if(capturer != null) { try { capturer.stopCapture(); capturer.dispose(); } catch(Exception ignored) {} capturer = null; }
        if(peer != null) { peer.close(); peer = null; }
        if(audioChannel != null) { audioChannel.close(); audioChannel = null; }
        say("Transmissão parada.");
    }
    private void say(String s) { runOnUiThread(() -> status.setText(s)); }
}