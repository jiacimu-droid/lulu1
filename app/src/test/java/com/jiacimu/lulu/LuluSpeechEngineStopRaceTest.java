package com.jiacimu.lulu;
import android.app.Application;
import android.media.MediaPlayer;
import android.media.AudioAttributes;
import android.speech.tts.TextToSpeech;
import java.io.*;
import java.nio.file.Files;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.junit.*;
import org.junit.runner.RunWith;
import org.robolectric.*;
import org.robolectric.annotation.*;
import org.robolectric.shadows.*;
import kotlin.coroutines.EmptyCoroutineContext;
import kotlinx.coroutines.CoroutineScopeKt;
@RunWith(RobolectricTestRunner.class)
@Config(manifest=Config.NONE,sdk=28,application=Application.class,shadows=LuluSpeechEngineStopRaceTest.FakePlayer.class)
public class LuluSpeechEngineStopRaceTest {
  @Implements(MediaPlayer.class)
  public static class FakePlayer {
    static volatile CountDownLatch entered, resume;
    static final AtomicInteger starts=new AtomicInteger(), releases=new AtomicInteger();
    String path;
    static final java.util.Map<String,MediaPlayer.OnCompletionListener> callbacks =
        new java.util.concurrent.ConcurrentHashMap<>();
    @Implementation protected void setOnCompletionListener(MediaPlayer.OnCompletionListener listener){
      callbacks.put(path,listener);
    }
    @Implementation protected void setAudioAttributes(AudioAttributes ignored) {}
    @Implementation protected void setDataSource(String path) {this.path=path;}
    @Implementation protected void prepare() throws IOException {
      if (!path.endsWith("old.wav")) return;
      entered.countDown();
      try { if (!resume.await(4,TimeUnit.SECONDS)) throw new IOException("barrier timed out"); }
      catch(InterruptedException ex){throw new IOException(ex);}
    }
    @Implementation protected void start(){starts.incrementAndGet();}
    @Implementation protected void release(){releases.incrementAndGet();}
  }
  static Object field(Object o,String key) throws Exception{
    var f=o.getClass().getDeclaredField(key); f.setAccessible(true);return f.get(o);
  }
  static void begin(LuluSpeechEngine engine,File base,ChatVoiceTicket ticket) {
    engine.speakAndCache("test",base,CoroutineScopeKt.CoroutineScope(EmptyCoroutineContext.INSTANCE),
      null,null,()->true,"phone_direct",null,ticket);
  }
  @Test public void stopAndNextWhileSystemOnDoneIsPreparing() throws Exception {
    FakePlayer.entered=new CountDownLatch(1);FakePlayer.resume=new CountDownLatch(1);
    FakePlayer.starts.set(0);FakePlayer.releases.set(0);
    var app=RuntimeEnvironment.getApplication();
    var dir=Files.createTempDirectory(app.getCacheDir().toPath(),"tts-fixture").toFile();
    var engine=new LuluSpeechEngine(app);
    begin(engine,new File(dir,"old"),null);
    var pending=field(engine,"pendingSynthesis");
    var file=(File)field(pending,"file"); Files.write(file.toPath(),new byte[]{1,2,3});
    var id=(String)field(pending,"utteranceId");
    var listener=Shadows.shadowOf((TextToSpeech)field(engine,"systemTts")).getUtteranceProgressListener();
    var worker=new FutureTask<Void>(()->{listener.onDone(id);return null;});
    new Thread(worker,"synthetic-system-tts").start();
    try{
      Assert.assertTrue(FakePlayer.entered.await(3,TimeUnit.SECONDS));
      engine.stop();
      Files.write(new File(dir,"new.wav").toPath(),new byte[]{1,2,3});
      begin(engine,new File(dir,"new"),null);
      Object newer=field(engine,"player");
      Assert.assertNotNull(newer);
      Assert.assertEquals(1,FakePlayer.starts.get());
      FakePlayer.resume.countDown();worker.get(3,TimeUnit.SECONDS);
      Assert.assertSame(newer,field(engine,"player"));
      if (FakePlayer.starts.get()==1) Assert.assertEquals("only stale player released",1,FakePlayer.releases.get());
      Assert.assertEquals("late callback must not start its old file",1,FakePlayer.starts.get());
    }finally{FakePlayer.resume.countDown();engine.shutdown();}
  }

  @Test public void queuedChatTicketRetainsNormalPlayAndDropsWithdrawnStage() throws Exception {
    FakePlayer.starts.set(0);
    var app=RuntimeEnvironment.getApplication();
    var dir=Files.createTempDirectory(app.getCacheDir().toPath(),"tts-ticket").toFile();
    var engine=new LuluSpeechEngine(app);
    try {
      for (boolean withdrawn:new boolean[]{false,true}) {
        var base=new File(dir,"ticket-"+withdrawn);
        var ticket=new ChatVoiceTicket("msg-"+withdrawn,false);
        begin(engine,base,ticket);
        var pending=field(engine,"pendingSynthesis");
        var file=(File)field(pending,"file"); Files.write(file.toPath(),new byte[]{1,2,3});
        if (withdrawn) ticket.withdraw();
        var listener=Shadows.shadowOf((TextToSpeech)field(engine,"systemTts")).getUtteranceProgressListener();
        listener.onDone((String)field(pending,"utteranceId"));
        Shadows.shadowOf(android.os.Looper.getMainLooper()).idle();
        Assert.assertFalse(file.exists());
        Assert.assertEquals(!withdrawn,new File(base+".wav").exists());
        Assert.assertEquals(1,FakePlayer.starts.get());
      }
      begin(engine,new File(dir,"unplayed"),null);
      var file=(File)field(field(engine,"pendingSynthesis"),"file");
      Files.write(file.toPath(),new byte[]{1,2,3});
      engine.stop();
      Assert.assertFalse(file.exists());
    }finally{engine.shutdown();}
  }

  @Test public void oldCompletionAfterStopCannotNotifyOrRetireTheNewPlayback() throws Exception {
    FakePlayer.starts.set(0);
    FakePlayer.callbacks.clear();
    var app=RuntimeEnvironment.getApplication();
    var dir=Files.createTempDirectory(app.getCacheDir().toPath(),"tts-completion").toFile();
    var engine=new LuluSpeechEngine(app);
    var states=new java.util.ArrayList<Boolean>();
    engine.setOnPlaybackState(value->{states.add(value);return kotlin.Unit.INSTANCE;});
    try {
      var earlier=new File(dir,"earlier");
      var earlierWav=new File(dir,"earlier.wav");
      Files.write(earlierWav.toPath(),new byte[]{1});
      begin(engine,earlier,null);
      var old=(MediaPlayer)field(engine,"player");
      Assert.assertNotNull(old);
      var oldCompletion=FakePlayer.callbacks.get(earlierWav.getAbsolutePath());
      Assert.assertNotNull(oldCompletion);
      engine.stop();
      Files.write(new File(dir,"current.wav").toPath(),new byte[]{1});
      begin(engine,new File(dir,"current"),null);
      var current=field(engine,"player");
      Assert.assertNotNull(current);
      var prior=new java.util.ArrayList<>(states);
      oldCompletion.onCompletion(old);
      Assert.assertSame(current,field(engine,"player"));
      Assert.assertEquals(prior,states);
      Assert.assertEquals(2,FakePlayer.starts.get());
    }finally{engine.shutdown();}
  }

  static void playPreviewFile(LuluSpeechEngine engine, File file) throws Exception {
    var method=LuluSpeechEngine.class.getDeclaredMethod("playAudioFile",File.class,long.class,
        boolean.class,kotlin.jvm.functions.Function1.class,ChatVoiceTicket.class);
    method.setAccessible(true);
    method.invoke(engine,file,(Long)field(engine,"playbackGeneration"),true,null,null);
  }

  @Test public void stoppedOrReplacedPreviewOwnsOnlyItsCreatedTempFile() throws Exception {
    FakePlayer.callbacks.clear();
    var app=RuntimeEnvironment.getApplication();
    var engine=new LuluSpeechEngine(app);
    try {
      var first=File.createTempFile("minimax-preview-", ".mp3", app.getCacheDir());
      var second=File.createTempFile("moss-preview-", ".mp3", app.getCacheDir());
      playPreviewFile(engine,first);
      var old=(MediaPlayer)field(engine,"player");
      var oldCallback=FakePlayer.callbacks.get(first.getAbsolutePath());
      playPreviewFile(engine,second);
      Assert.assertFalse("replaced preview temp must be retired",first.exists());
      Assert.assertTrue(second.exists());
      var current=field(engine,"player");
      oldCallback.onCompletion(old);
      Assert.assertTrue(second.exists());
      Assert.assertSame(current,field(engine,"player"));
      engine.stop();
      Assert.assertFalse("stop cleans its own preview without relying on callback",second.exists());
    }finally{engine.shutdown();}
  }
}
