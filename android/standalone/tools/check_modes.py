from pathlib import Path
import re,subprocess,os
root=Path(__file__).resolve().parent
src=root.parent
s=src/'shellserver/src/com/jemcik/jemrec/shell'
a=src/'app/src/main/java/com/jemcik/jemrec'
out=src/'build/checks'
out.mkdir(parents=True,exist_ok=True)
v=(s/'Voip.java').read_text('utf8')
rs=(s/'RecordingSession.java').read_text('utf8')
def find(pattern,text=v):
 m=re.search(pattern,text,re.S)
 assert m,pattern
 return m.group(1)
# Reuse the preview's real retry loop, permission decisions and factory guard.
# Substitute a counter for the actual Android microphone and a fake playback source.
body="""package com.jemcik.jemrec.shell;
public class CheckModes {
 interface AudioCapture {}
 static int opens;
 static class Capture implements AudioCapture {
  final boolean withMic;
  volatile boolean micDropped;
  boolean micReopened;
  Capture(boolean withMic) { %s }
  void mic() {
    %s
    opens++;
  }
  void reopen() {
    if (%s) return;
    micReopened=true; mic();
  }
  void start() {
    if (!withMic) { micDropped=true; } else mic();
  }
 }
 %s
 static void require(boolean b){if(!b)throw new AssertionError();}
 static void scenario(boolean messengerMic,boolean early,boolean dropped,boolean failedReplacement) {
   opens=0;
   Capture original=new Capture(%s);
   RestartLoop<Capture> loop=new RestartLoop<>(original,new RestartLoop.Captures<Capture>(){
     long clock; int tries;
     public Capture make(Capture failed){return new Capture(%s);}
     public void start(Capture c) throws Exception {
        if(++tries>5)throw new AssertionError();
        if(failedReplacement && tries==1)throw new Exception("simulated startup failure");
        c.start();
     }
     public void stop(Capture c){}
     public void sleep(long ms){clock+=ms;}
     public long nowMs(){return clock;}
     public void log(String l,boolean e){}
     public void note(String l){}
   });
   if(early)loop.firstFailed();else original.start();
   if(dropped)original.micDropped=true;
   int before=opens;
   require(loop.read(c->c==original ? -6:960)==960);
   Capture fresh=loop.current();
   require(fresh!=original);
   fresh.reopen();
   if(!messengerMic || dropped) {
      require(opens==before);
      try{fresh.mic();throw new AssertionError();}catch(IllegalStateException expected){}
   }else require(opens==before+2);
   if(!messengerMic)require(opens==0);
   System.out.println("PASS mic="+messengerMic+" early="+early+" dropped="+dropped+" retryFailure="+failedReplacement+" simulatedOpens="+opens);
 }
 public static void main(String[] args){
   boolean[] flags={false,true};
   for(boolean mic:flags)for(boolean early:flags)for(boolean fail:flags) scenario(mic,early,false,fail);
   scenario(true,false,true,false);scenario(true,false,true,true);
 }
}
""" % (find(r'(this.withMic = withMic;.*?this.micDropped = !withMic;)'),find(r'private AudioRecord mic\(\) \{\s*(if .*?\})'),find(r'private void reopenMic.*?if \((.*?)\) \{'),find(r'(static boolean micKept\(AudioCapture failed\) \{.*?\n    \})'),find(r'first = app != null \? Voip.newCapture\((.*?), level\)',rs),find(r'\? Voip.newCapture\((messengerMic && .*?), level\)',rs).replace("Voip.",""))
assert 'if (!withMic) {' in v and v.count('AudioRecord mic = mic();')==1
assert v.count('MediaRecorder.AudioSource.MIC')==1
assert 'if (np != null && np.failed != 0 && near != null)' in v
assert 'boolean messengerStart' in (s/'Commands.java').read_text('utf8')
wire=(s/'Wire.java').read_text('utf8')
client=(a/'recorder/DaemonClient.kt').read_text('utf8')
for cmd,ch in [('START_REMOTE','r'),('START_BOTH','b')]:
 assert f"{cmd} = '{ch}';" in wire and wire.count(f"= '{ch}';")==1
assert "if (both) 'b' else 'r'" in client
assert 'command == Wire.START_BOTH' in (s/'Commands.java').read_text('utf8')
assert 'return beginRecording(incoming, app, appIncoming, false);' in (s/'Calls.java').read_text('utf8')
assert 'from == ACTION_BOTH' in (a/'capture/CallMonitorService.kt').read_text('utf8')
print("PASS source checks: command mapping, default, factory and reopen guards",flush=True)
(out/'CheckModes.java').write_text(body,'utf8')
bin=Path(os.environ['JAVA_HOME'])/'bin'
subprocess.run([bin/'javac.exe','-encoding','UTF-8','-d',out,out/'CheckModes.java',*[s/(n+'.java') for n in ['RestartLoop','RestartPolicy','Nullable']]],check=True)
subprocess.run([bin/'java.exe','-cp',out,'com.jemcik.jemrec.shell.CheckModes'],check=True,timeout=30)
