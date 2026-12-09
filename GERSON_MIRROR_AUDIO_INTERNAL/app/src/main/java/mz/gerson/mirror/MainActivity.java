package mz.gerson.mirror;

import android.app.Activity;
import android.content.*;
import android.media.*;
import android.media.projection.*;
import android.os.*;
import android.view.*;
import android.widget.*;
import androidx.appcompat.app.AppCompatActivity;
import com.journeyapps.barcodescanner.ScanContract;
import com.journeyapps.barcodescanner.ScanOptions;
import com.journeyapps.barcodescanner.ScanIntentResult;
import org.webrtc.*;
import java.nio.ByteBuffer;
import java.util.*;

public class MainActivity extends AppCompatActivity {
    private static final int CAPTURE_REQUEST=7001;
    private static final int SAMPLE_RATE=48000, FRAME_SAMPLES=960;
    private MediaProjectionManager projectionManager;
    private PeerConnectionFactory factory;
    private PeerConnection peer;
    private DataChannel audioChannel;
    private VideoTrack videoTrack;
    private ScreenCapturerAndroid capturer;
    private AudioRecord playbackRecord;
    private Thread audioThread;
    private volatile boolean audioRunning=false, offerPublished=false;
    private EglBase egl;
    private EditText answerBox;
    private TextView status;
    private String offerJson="";
    private final androidx.activity.result.ActivityResultLauncher<ScanOptions> qrScanner =
        registerForActivityResult(new ScanContract(), result -> {
            String contents=result.getContents();
            if(contents!=null && !contents.trim().isEmpty()){
                answerBox.setText(contents.trim());
                applyAnswer();
            } else say("Leitura QR cancelada.");
        });

    @Override public void onCreate(Bundle b){
        super.onCreate(b);
        projectionManager=(MediaProjectionManager)getSystemService(MEDIA_PROJECTION_SERVICE);
        buildUi(); initializeWebRtc();
    }

    private void buildUi(){
        LinearLayout l=new LinearLayout(this); l.setOrientation(1); l.setPadding(22,22,22,22);
        TextView title=new TextView(this); title.setText("GERSON MIRROR — ÁUDIO INTERNO"); title.setTextSize(21);
        status=new TextView(this); status.setText("PRONTO\n1. Espelhe o ecrã. 2. Crie o código. 3. Abra o recetor no Chromebook.");
        status.setTextSize(16);
        Button start=new Button(this); start.setText("ESPELHAR ECRÃ"); start.setMinHeight(dp(58));
        Button offer=new Button(this); offer.setText("CRIAR CÓDIGO DE LIGAÇÃO");
        Button copy=new Button(this); copy.setText("COPIAR OFERTA PARA O SITE");
        answerBox=new EditText(this); answerBox.setHint("Resposta do Chromebook (ou leia o QR)"); answerBox.setMinLines(4);
        Button scan=new Button(this); scan.setText("▣  LER QR CODE DO CHROMEBOOK");
        Button apply=new Button(this); apply.setText("APLICAR RESPOSTA");
        Button stop=new Button(this); stop.setText("PARAR ESPELHAMENTO");
        l.addView(title); l.addView(status); l.addView(start); l.addView(offer); l.addView(copy);
        l.addView(answerBox); l.addView(scan); l.addView(apply); l.addView(stop); setContentView(l);
        start.setOnClickListener(v->{
            if(capturer!=null){say("O espelhamento já está ativo.");return;}
            say("A aguardar autorização do Android…");
            startActivityForResult(projectionManager.createScreenCaptureIntent(),CAPTURE_REQUEST);
        });
        offer.setOnClickListener(v->createOffer());
        copy.setOnClickListener(v->{
            if(offerJson.isEmpty()){say("Crie primeiro o código de ligação.");return;}
            ((android.content.ClipboardManager)getSystemService(CLIPBOARD_SERVICE))
                .setPrimaryClip(ClipData.newPlainText("GERSON MIRROR OFFER",offerJson));
            say("Oferta copiada. Cole-a no site do Chromebook.");
        });
        scan.setOnClickListener(v->{
            ScanOptions options=new ScanOptions(); options.setPrompt("Aponte para o QR do Chromebook");
            options.setBeepEnabled(false); options.setOrientationLocked(false); options.setDesiredBarcodeFormats(ScanOptions.QR_CODE);
            qrScanner.launch(options);
        });
        apply.setOnClickListener(v->applyAnswer()); stop.setOnClickListener(v->stopAll());
    }
    private int dp(int n){return (int)(n*getResources().getDisplayMetrics().density);}
    private void initializeWebRtc(){
        PeerConnectionFactory.initialize(PeerConnectionFactory.InitializationOptions.builder(this).createInitializationOptions());
        egl=EglBase.create();
        factory=PeerConnectionFactory.builder()
            .setVideoEncoderFactory(new DefaultVideoEncoderFactory(egl.getEglBaseContext(),true,true))
            .setVideoDecoderFactory(new DefaultVideoDecoderFactory(egl.getEglBaseContext())).createPeerConnectionFactory();
    }
    @Override protected void onActivityResult(int req,int result,Intent data){
        super.onActivityResult(req,result,data);
        if(req!=CAPTURE_REQUEST||result!=RESULT_OK||data==null)return;
        try{
            capturer=new ScreenCapturerAndroid(data,new MediaProjection.Callback(){@Override public void onStop(){say("Captura terminada.");}});
            SurfaceTextureHelper helper=SurfaceTextureHelper.create("ScreenCapture",egl.getEglBaseContext());
            VideoSource source=factory.createVideoSource(true);
            capturer.initialize(helper,getApplicationContext(),source.getCapturerObserver());
            capturer.startCapture(1920,1080,60);
            videoTrack=factory.createVideoTrack("screen0",source);
            startPlaybackAudioCapture(data);
            say("Captura iniciada. Crie o código para ligar ao Chromebook.");
        }catch(Exception e){say("Erro ao iniciar captura: "+e.getMessage());}
    }
    private void startPlaybackAudioCapture(Intent data){
        if(Build.VERSION.SDK_INT<29){say("Áudio interno requer Android 10+.");return;}
        try{
            MediaProjection mp=projectionManager.getMediaProjection(RESULT_OK,data);
            AudioPlaybackCaptureConfiguration config=new AudioPlaybackCaptureConfiguration.Builder(mp)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA).addMatchingUsage(AudioAttributes.USAGE_GAME).build();
            int min=AudioRecord.getMinBufferSize(SAMPLE_RATE,AudioFormat.CHANNEL_IN_MONO,AudioFormat.ENCODING_PCM_16BIT);
            playbackRecord=new AudioRecord.Builder().setAudioFormat(new AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(SAMPLE_RATE)
                .setChannelMask(AudioFormat.CHANNEL_IN_MONO).build())
                .setBufferSizeInBytes(Math.max(min,FRAME_SAMPLES*4)).setAudioPlaybackCaptureConfig(config).build();
            if(playbackRecord.getState()!=AudioRecord.STATE_INITIALIZED){say("Áudio interno não autorizado pelo Android.");return;}
            playbackRecord.startRecording(); audioRunning=true;
            audioThread=new Thread(()->{
                byte[] frame=new byte[FRAME_SAMPLES*2];
                while(audioRunning){int total=0;while(total<frame.length&&audioRunning){
                    int n=playbackRecord.read(frame,total,frame.length-total);if(n>0)total+=n;else if(n<0)break;
                }if(total==frame.length)sendPcm(frame);}
            },"PlaybackAudioCapture"); audioThread.start();
        }catch(Exception e){say("Vídeo ativo; áudio interno indisponível: "+e.getMessage());}
    }
    private void sendPcm(byte[] pcm){
        DataChannel ch=audioChannel;if(ch==null||ch.state()!=DataChannel.State.OPEN)return;
        try{ch.send(new DataChannel.Buffer(ByteBuffer.wrap(pcm),true));}catch(Exception ignored){}
    }
    private void createOffer(){
        if(videoTrack==null){say("Primeiro toque em ESPELHAR ECRÃ e autorize.");return;}
        if(peer!=null){peer.close();peer=null;}
        PeerConnection.IceServer stun=PeerConnection.IceServer.builder("stun:stun.l.google.com:19302").createIceServer();
        PeerConnection.RTCConfiguration cfg=new PeerConnection.RTCConfiguration(Collections.singletonList(stun));
        cfg.sdpSemantics=PeerConnection.SdpSemantics.UNIFIED_PLAN;
        offerPublished=false; offerJson="";
        peer=factory.createPeerConnection(cfg,new PeerConnection.Observer(){
            public void onSignalingChange(PeerConnection.SignalingState s){}
            public void onIceConnectionChange(PeerConnection.IceConnectionState s){say("Ligação: "+s);}
            public void onIceConnectionReceivingChange(boolean b){}
            public void onIceGatheringChange(PeerConnection.IceGatheringState s){if(s==PeerConnection.IceGatheringState.COMPLETE)publishOffer();}
            public void onIceCandidate(IceCandidate c){}
            public void onIceCandidatesRemoved(IceCandidate[] c){}
            public void onAddStream(MediaStream s){}
            public void onRemoveStream(MediaStream s){}
            public void onDataChannel(DataChannel d){}
            public void onRenegotiationNeeded(){}
            public void onAddTrack(RtpReceiver r,MediaStream[] s){}
            public void onConnectionChange(PeerConnection.PeerConnectionState s){}
        });
        if(peer==null){say("Não foi possível criar a ligação WebRTC.");return;}
        peer.addTrack(videoTrack,Collections.singletonList("screen"));
        DataChannel.Init init=new DataChannel.Init(); init.ordered=false; init.maxRetransmits=0;
        audioChannel=peer.createDataChannel("gerson-audio-pcm",init);
        peer.createOffer(new SdpObserver(){
            public void onCreateSuccess(SessionDescription d){peer.setLocalDescription(new SdpObserver(){
                public void onSetSuccess(){if(peer.iceGatheringState()==PeerConnection.IceGatheringState.COMPLETE)publishOffer();
                    new Handler(Looper.getMainLooper()).postDelayed(()->{if(!offerPublished)say("A recolher dados de ligação. Aguarde mais alguns segundos.");},15000);}
                public void onSetFailure(String e){say("Erro ao guardar oferta: "+e);}
                public void onCreateSuccess(SessionDescription x){}
                public void onCreateFailure(String e){}
            },d);}
            public void onSetSuccess(){}
            public void onCreateFailure(String e){say("Falha ao criar oferta: "+e);}
            public void onSetFailure(String e){}
        },new MediaConstraints());
        say("A preparar código de ligação…");
    }
    private synchronized void publishOffer(){
        if(offerPublished||peer==null)return;
        SessionDescription local=peer.getLocalDescription();if(local==null||local.description==null)return;
        try{org.json.JSONObject j=new org.json.JSONObject();j.put("type","offer");j.put("sdp",local.description);
            offerJson=j.toString();offerPublished=true;say("Código pronto. Copie a oferta e cole no site do Chromebook.");}
        catch(Exception e){say("Erro ao preparar código: "+e.getMessage());}
    }
    private void applyAnswer(){
        if(peer==null){say("Crie primeiro a oferta e aguarde o código.");return;}
        try{
            String raw=answerBox.getText().toString().trim();
            org.json.JSONObject j=new org.json.JSONObject(raw);
            String sdp=j.getString("sdp");
            SessionDescription a=new SessionDescription(SessionDescription.Type.ANSWER,sdp);
            peer.setRemoteDescription(new SdpObserver(){
                public void onSetSuccess(){say("Resposta aplicada. A ligar ao Chromebook…");}
                public void onSetFailure(String e){say("Resposta recusada: "+e);}
                public void onCreateSuccess(SessionDescription d){}
                public void onCreateFailure(String e){}
            },a);
        }catch(Exception e){say("Resposta inválida. Leia o QR do site ou cole o JSON completo.");}
    }
    private void stopAll(){
        audioRunning=false;
        if(playbackRecord!=null){try{playbackRecord.stop();playbackRecord.release();}catch(Exception ignored){}playbackRecord=null;}
        if(capturer!=null){try{capturer.stopCapture();capturer.dispose();}catch(Exception ignored){}capturer=null;}
        if(peer!=null){peer.close();peer=null;} if(audioChannel!=null){audioChannel.close();audioChannel=null;}
        videoTrack=null; offerJson=""; say("Transmissão parada.");
    }
    private void say(String s){runOnUiThread(()->status.setText(s));}
    @Override protected void onDestroy(){stopAll();if(factory!=null)factory.dispose();if(egl!=null)egl.release();super.onDestroy();}
}